package scboardgame.server.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import engine.Engine;
import engine.EngineImpl;
import engine.ReduceResult;
import engine.catalog.Catalog;
import engine.catalog.CatalogFixtures;
import engine.command.Command;
import engine.command.Rejection;
import engine.rules.RuleId;
import engine.state.GameState;
import engine.state.PlayerId;
import engine.state.Ruleset;
import engine.view.PlayerView;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.pcollections.HashTreePSet;
import org.pcollections.TreePVector;
import scboardgame.server.bootstrap.Bootstrap;

/**
 * Proves the P2 task 2 extraction of {@link JournalFold} out of {@code DurableJournal} was
 * behavior-preserving, and pins the two properties {@code DurableJournal}'s class javadoc documents
 * that {@code PostgresJournal} now inherits by sharing the same loop.
 *
 * <p>The strongest available check on "matches pre-extraction {@code DurableJournal} behavior" is
 * not to compare {@code JournalFold} against {@code DurableJournal} — they are the same code now,
 * so that comparison is vacuous. Instead {@link #fromScratchMatchesAnIndependentReferenceFold()}
 * compares it against a <em>literal transcription of the pre-extraction {@code fullFold} loop},
 * kept in this test file. If someone later "optimizes" the shared fold in a way that changes its
 * answer, this fails even though every {@code DurableJournal} test still uses the changed code on
 * both sides of its own assertions.
 */
class JournalFoldTest {

    private final Catalog catalog = CatalogFixtures.m1Stub();
    private final Engine engine = new EngineImpl(catalog);

    private static final Journal.Seed SEED = new Journal.Seed(
            TreePVector.from(List.of(Bootstrap.PLAYER_ONE, Bootstrap.PLAYER_TWO)),
            new Ruleset(false, HashTreePSet.empty()),
            4242L);

    @Test
    void anEmptyRecordListFoldsToNewGameWithNextSeqOne() {
        JournalFold.Result result = JournalFold.fromScratch(SEED, List.of(), engine);

        assertEquals(GameState.newGame(SEED.players(), SEED.ruleset(), SEED.seed()), result.state(),
                "an empty journal must fold to exactly newGame(seed) — the brand-new-game case");
        assertTrue(result.entries().isEmpty());
        assertEquals(1, result.nextSeq(),
                "a brand-new game's first command must be assigned seq 1, not 0");
    }

    @Test
    void fromScratchReproducesTheLiveStateAndItsSeqRun() {
        Driven driven = drive();

        JournalFold.Result folded = JournalFold.fromScratch(SEED, driven.records(), engine);

        assertEquals(driven.finalState(), folded.state(),
                "folding the recorded commands from newGame must reproduce the live state exactly");
        assertEquals(driven.watermark() + 1, folded.nextSeq(),
                "the fold's resume seq must be exactly one past the live watermark");
        assertEquals(driven.entries().size(), folded.entries().size());
        for (int i = 0; i < driven.entries().size(); i++) {
            Journal.Entry live = driven.entries().get(i);
            Journal.Entry replayed = folded.entries().get(i);
            assertEquals(live.firstSeq(), replayed.firstSeq(),
                    "the replayed entry must keep the seq the original commit was assigned");
            assertEquals(live.command(), replayed.command());
            assertEquals(live.events(), replayed.events(),
                    "replaying a recorded command must re-emit exactly the events it was committed with");
        }
    }

    /**
     * The behavior-preservation proof: the shared fold agrees, component for component, with a
     * transcription of the loop {@code DurableJournal.fullFold} contained before the extraction.
     */
    @Test
    void fromScratchMatchesAnIndependentReferenceFold() {
        Driven driven = drive();

        JournalFold.Result actual = JournalFold.fromScratch(SEED, driven.records(), engine);
        JournalFold.Result reference = preExtractionFullFold(SEED, driven.records(), engine);

        assertEquals(reference.state(), actual.state());
        assertEquals(reference.nextSeq(), actual.nextSeq());
        assertEquals(reference.entries(), actual.entries());
    }

    /**
     * S6 Hazard A, structurally: the fold reaches the reducer directly and exactly once per record.
     * {@code GameHost.submit} is not even reachable from here — {@link JournalFold#fromScratch}
     * takes no host and no journal — but a spy makes the "exactly once, no re-entry, no
     * re-append" part observable rather than merely argued.
     */
    @Test
    void replayCallsReduceOncePerRecordAndNeverRoutesThroughGameHost() {
        Driven driven = drive();
        AtomicInteger reduceCalls = new AtomicInteger();
        Engine counting = new DelegatingEngine(engine) {
            @Override
            public ReduceResult reduce(GameState state, Command command) {
                reduceCalls.incrementAndGet();
                return super.reduce(state, command);
            }
        };

        JournalFold.Result folded = JournalFold.fromScratch(SEED, driven.records(), counting);

        assertEquals(driven.records().size(), reduceCalls.get(),
                "the fold must call engine.reduce exactly once per recorded command — no re-entry, "
                        + "no skipped record, and nothing routed back through the single-writer pipeline");
        assertEquals(driven.finalState(), folded.state());
    }

    /**
     * The load-bearing failure signal (plan.md §2): an engine whose command set has reshaped since
     * a journal was written must make that <em>loud</em>, naming where in the journal it broke —
     * never silently skip the record and rebuild a state that never happened.
     */
    @Test
    void aCommandRefusedByTheCurrentReducerThrowsNamingTheFirstSeqAndTheCommand() {
        Driven driven = drive();
        // A reducer that refuses everything stands in for "the engine reshaped its command set
        // since this journal was written" — deterministically, without depending on which
        // particular command today's engine happens to reject at which particular point.
        Engine refusesEverything = new DelegatingEngine(engine) {
            @Override
            public ReduceResult reduce(GameState state, Command command) {
                return new ReduceResult.Refused(new Rejection.GameOver(RuleId.WIN_BG_020));
            }
        };
        JournalFold.Record offending = driven.records().get(0);

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () ->
                JournalFold.fromScratch(SEED, driven.records(), refusesEverything));

        assertTrue(thrown.getMessage().contains("firstSeq " + offending.firstSeq()),
                "the failure must name the offending firstSeq, got: " + thrown.getMessage());
        assertTrue(thrown.getMessage().contains(offending.command().toString()),
                "the failure must name the offending command, got: " + thrown.getMessage());
        assertTrue(thrown.getMessage().contains("refused by the current reducer"),
                "the failure must say why, got: " + thrown.getMessage());
    }

    /** The refusal must be reported at the record it actually happened on, not the first one. */
    @Test
    void aRefusalPartWayThroughNamesThatRecordsFirstSeqNotTheFirst() {
        Driven driven = drive();
        assertTrue(driven.records().size() > 3, "this test needs a few records to fail part-way through");
        JournalFold.Record offending = driven.records().get(2);
        Engine refusesTheThird = new DelegatingEngine(engine) {
            private int seen = 0;

            @Override
            public ReduceResult reduce(GameState state, Command command) {
                if (seen++ == 2) {
                    return new ReduceResult.Refused(new Rejection.GameOver(RuleId.WIN_BG_020));
                }
                return super.reduce(state, command);
            }
        };

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () ->
                JournalFold.fromScratch(SEED, driven.records(), refusesTheThird));

        assertTrue(thrown.getMessage().contains("firstSeq " + offending.firstSeq()),
                "the failure must name the third record's own firstSeq, got: " + thrown.getMessage());
    }

    /**
     * Engine drift that still <em>reduces</em> — the quiet half of the hazard. A recorded command
     * that now emits a different number of events must fail the fold loudly, naming the seq and both
     * counts, rather than silently renumbering everything after it.
     *
     * <p>Without this check the fold succeeds and the damage surfaces much later and much worse: the
     * resumed {@code nextSeq} collides with a stored entry, the next append hits {@code ON CONFLICT},
     * and {@code PostgresJournal.disambiguate} finds a different command at that seq and reports
     * <b>"another writer owns this game"</b> — sending an operator to hunt a split-brain that does
     * not exist.
     */
    @Test
    void aRecordWhoseStoredEventCountDisagreesWithTheReducerThrowsNamingBothCounts() {
        Driven driven = drive();
        JournalFold.Record original = driven.records().get(1);
        // Stands in for "the engine now emits one more event for this command than it did when the
        // journal was written" — the shape of change plan.md §2 says has already happened four times.
        List<JournalFold.Record> drifted = new ArrayList<>(driven.records());
        drifted.set(1, new JournalFold.Record(
                original.firstSeq(), original.eventCount() + 1, original.command()));

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () ->
                JournalFold.fromScratch(SEED, drifted, engine));

        assertTrue(thrown.getMessage().contains("firstSeq " + original.firstSeq()),
                "the failure must name where the journal stopped being foldable, got: " + thrown.getMessage());
        assertTrue(thrown.getMessage().contains("recorded as emitting " + (original.eventCount() + 1)),
                "the failure must name the RECORDED count, got: " + thrown.getMessage());
        assertTrue(thrown.getMessage().contains("emitted " + original.eventCount()),
                "the failure must name the count today's reducer produced, got: " + thrown.getMessage());
        assertTrue(thrown.getMessage().contains("NOT a second writer"),
                "the failure must steer the reader away from a split-brain diagnosis, since that is "
                        + "exactly where the un-checked version of this bug sends them. Got: "
                        + thrown.getMessage());
    }

    /** The drift check must not fire on a healthy journal — every count matches, so the fold succeeds. */
    @Test
    void aFaithfullyRecordedEventCountDoesNotTripTheDriftCheck() {
        Driven driven = drive();
        for (JournalFold.Record record : driven.records()) {
            assertTrue(record.eventCount() > 0, "every recorded batch must claim at least one event");
        }

        JournalFold.Result folded = JournalFold.fromScratch(SEED, driven.records(), engine);

        assertEquals(driven.finalState(), folded.state());
        for (int i = 0; i < driven.records().size(); i++) {
            assertEquals(driven.records().get(i).eventCount(), folded.entries().get(i).events().size(),
                    "the replayed event count must match the recorded one for entry " + i);
        }
    }

    /** A fold is a pure function of its inputs: folding twice yields equal results. */
    @Test
    void foldingIsPureAndRepeatable() {
        Driven driven = drive();

        JournalFold.Result first = JournalFold.fromScratch(SEED, driven.records(), engine);
        JournalFold.Result second = JournalFold.fromScratch(SEED, driven.records(), engine);

        assertEquals(first.state(), second.state());
        assertEquals(first.entries(), second.entries());
        assertEquals(first.nextSeq(), second.nextSeq());
    }

    @Test
    void recordLastSeqIsFirstSeqPlusEventCountMinusOne() {
        assertEquals(1, new JournalFold.Record(1, 1, null).lastSeq());
        assertEquals(5, new JournalFold.Record(3, 3, null).lastSeq());
    }

    // -- helpers --

    /** A driven game's journal, in the two shapes this test needs to compare. */
    private record Driven(List<JournalFold.Record> records, List<Journal.Entry> entries,
                          GameState finalState, long watermark) {
    }

    private Driven drive() {
        GameState initial = GameState.newGame(SEED.players(), SEED.ruleset(), SEED.seed());
        List<PlayerId> seats = List.copyOf(SEED.players());
        Journal journal = new InMemoryJournal(SEED);
        GameHost host = new GameHost(catalog, initial, journal);
        try {
            GameDriver.driveOneFullRound(host, engine, seats);
            List<Journal.Entry> entries = journal.entriesFrom(0);
            List<JournalFold.Record> records = new ArrayList<>();
            for (Journal.Entry entry : entries) {
                records.add(new JournalFold.Record(entry.firstSeq(), entry.events().size(), entry.command()));
            }
            assertTrue(records.size() > 1, "the drive must have produced a real journal to fold");
            return new Driven(records, entries, host.currentState(), host.watermark());
        } finally {
            host.close();
        }
    }

    /**
     * A verbatim transcription of {@code DurableJournal.fullFold} as it read immediately before the
     * P2 task 2 extraction (commit f8bf34b's {@code DurableJournal.java:314-330}), kept here as an
     * independent oracle. Do not refactor it to call {@link JournalFold} — that would make
     * {@link #fromScratchMatchesAnIndependentReferenceFold()} assert nothing at all.
     */
    private static JournalFold.Result preExtractionFullFold(
            Journal.Seed seed, List<JournalFold.Record> records, Engine engine) {
        GameState state = GameState.newGame(seed.players(), seed.ruleset(), seed.seed());
        List<Journal.Entry> entries = new ArrayList<>();
        long nextSeq = 1;
        for (JournalFold.Record record : records) {
            ReduceResult result = engine.reduce(state, record.command());
            if (!(result instanceof ReduceResult.Reduced reduced)) {
                throw new IllegalStateException(
                        "durable journal replay failed at firstSeq " + record.firstSeq() + ": "
                                + record.command() + " was refused by the current reducer (" + result + ")");
            }
            entries.add(new Journal.Entry(record.firstSeq(), record.command(), reduced.events()));
            state = reduced.state();
            nextSeq = record.firstSeq() + reduced.events().size();
        }
        return new JournalFold.Result(state, entries, nextSeq);
    }

    /** Forwards every {@link Engine} call to a real engine, so subclasses override only what they test. */
    private static class DelegatingEngine implements Engine {

        private final Engine delegate;

        DelegatingEngine(Engine delegate) {
            this.delegate = delegate;
        }

        @Override
        public PlayerId actingAs(GameState state, PlayerId seat) {
            return delegate.actingAs(state, seat);
        }

        @Override
        public ReduceResult reduce(GameState state, Command command) {
            return delegate.reduce(state, command);
        }

        @Override
        public PlayerView viewFor(GameState state, PlayerId player) {
            return delegate.viewFor(state, player);
        }

        @Override
        public List<Command> legalCommands(GameState state, PlayerId player) {
            return delegate.legalCommands(state, player);
        }
    }

    /** Guards against the delegating double silently becoming a different engine. */
    @Test
    void theDelegatingEngineDoubleReallyDelegates() {
        GameState state = GameState.newGame(SEED.players(), SEED.ruleset(), SEED.seed());
        Engine wrapped = new DelegatingEngine(engine);
        assertEquals(engine.legalCommands(state, Bootstrap.PLAYER_ONE),
                wrapped.legalCommands(state, Bootstrap.PLAYER_ONE));
        assertSame(engine.viewFor(state, Bootstrap.PLAYER_ONE).getClass(),
                wrapped.viewFor(state, Bootstrap.PLAYER_ONE).getClass());
    }
}
