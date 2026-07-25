package scboardgame.server.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import engine.Engine;
import engine.EngineImpl;
import engine.catalog.Catalog;
import engine.catalog.CatalogFixtures;
import engine.command.Command;
import engine.event.Event;
import engine.state.GameState;
import engine.state.PlayerId;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.pcollections.TreePVector;
import scboardgame.server.bootstrap.Bootstrap;

/**
 * Hurdle 1 (persistence/plan.md §4, P2 task 6): {@code GameHost} burns its {@code nextSeq} range
 * <em>before</em> calling {@code journal.append}, because the append needs to know its own {@code
 * firstSeq} for its insert to be idempotent. With a local fsync an append effectively never fails,
 * so that was dormant. With a network round trip every transient failure would permanently burn a
 * seq range that nothing owns — a hole in the total order that {@code GameHostConcurrencyTest}
 * asserts against and that SSE resume depends on.
 *
 * <p><b>No database is involved here.</b> The failure is injected with a {@link Journal} test double
 * that throws on the <em>k</em>-th append, which makes this an exact, deterministic test of {@code
 * GameHost}'s own bookkeeping rather than of any particular storage backend — and it runs on any
 * machine, Docker or not.
 *
 * <p><b>This test must fail if {@code applyOnWriter}'s try/catch rollback is removed</b>; that is
 * its entire reason for existing, and it was verified empirically by removing the rollback and
 * observing the failure (recorded in the phase's "As implemented" note).
 */
class GameHostSeqRollbackTest {

    private final Catalog catalog = CatalogFixtures.m1Stub();
    private final Engine engine = new EngineImpl(catalog);

    @Test
    void aFailedAppendLeavesItsSeqRangeFreeForTheNextCommandToReuse() {
        Bootstrap.Provisioned provisioned = Bootstrap.twoPlayerBaseGame(4242L);
        List<PlayerId> seats = provisioned.seats();
        Journal.Seed seed = new Journal.Seed(
                TreePVector.from(seats), provisioned.ruleset(), provisioned.seed());
        // Fail the 3rd append: late enough that real history precedes it, early enough that the
        // game is nowhere near a terminal state and definitely still has legal commands to offer.
        ThrowingJournal journal = new ThrowingJournal(seed, 3, false);
        GameHost host = new GameHost(catalog, engine, provisioned.state(), journal);
        try {
            GameState stateBeforeFailure = null;
            long watermarkBeforeFailure = -1;
            long burnedFirstSeq = -1;
            long reusedFirstSeq = -1;
            int guard = 500;

            while (guard-- > 0 && reusedFirstSeq < 0) {
                PlayerId actor = null;
                Command chosen = null;
                for (PlayerId seat : seats) {
                    List<Command> offered = host.legalCommands(seat);
                    if (!offered.isEmpty()) {
                        actor = seat;
                        chosen = GameDriver.pick(offered);
                        break;
                    }
                }
                assertTrue(actor != null, "the driven game must always offer some seat a legal command");

                boolean aboutToFail = journal.appendsSeen() + 1 == journal.failOnAppend();
                if (aboutToFail) {
                    stateBeforeFailure = host.currentState();
                    watermarkBeforeFailure = host.watermark();
                }

                GameHost.SubmitResult result = host.submit(actor, chosen);

                if (aboutToFail) {
                    GameHost.Unavailable unavailable = assertInstanceOf(GameHost.Unavailable.class, result,
                            "a definitive append failure must surface as Unavailable, not as an exception "
                                    + "and certainly not as Refused (the command was perfectly legal)");
                    assertFalse(unavailable.fenced(),
                            "a plain I/O failure is transient, not a fencing failure");
                    burnedFirstSeq = journal.lastAttemptedFirstSeq();

                    // The failure touched nothing: same published state, same watermark, same journal.
                    assertEquals(stateBeforeFailure, host.currentState(),
                            "a failed append must leave `current` exactly as it was");
                    assertEquals(watermarkBeforeFailure, host.watermark(),
                            "a failed append must leave the watermark exactly as it was");
                    assertEquals(watermarkBeforeFailure, lastSeqOf(journal),
                            "a failed append must leave the journal exactly as it was");
                } else if (result instanceof GameHost.Accepted accepted && burnedFirstSeq > 0) {
                    // THE ASSERTION THIS TEST EXISTS FOR. Without the rollback, nextSeq stayed
                    // advanced past the failed batch and this comes back strictly greater —
                    // a permanent hole in the total order.
                    reusedFirstSeq = accepted.firstSeq();
                    assertEquals(burnedFirstSeq, reusedFirstSeq,
                            "the seq range burned by the failed append must be REUSED by the next "
                                    + "successful command — otherwise the failure leaves a permanent gap "
                                    + "in the total order (GameHost.applyOnWriter's rollback, P2 task 6)");
                }
            }

            assertTrue(burnedFirstSeq > 0, "the injected failure must actually have fired");
            assertTrue(reusedFirstSeq > 0, "a command must have succeeded after the injected failure");

            // The journal's own seqs form one gap-free total order across the failure.
            assertGapFree(journal);
        } finally {
            host.close();
        }
    }

    /** A fencing append failure classifies as {@code fenced}, so the HTTP layer can answer 409 not 503. */
    @Test
    void aFencedAppendFailureSurfacesAsFencedUnavailable() {
        Bootstrap.Provisioned provisioned = Bootstrap.twoPlayerBaseGame(4242L);
        List<PlayerId> seats = provisioned.seats();
        Journal.Seed seed = new Journal.Seed(
                TreePVector.from(seats), provisioned.ruleset(), provisioned.seed());
        ThrowingJournal journal = new ThrowingJournal(seed, 1, true);
        GameHost host = new GameHost(catalog, engine, provisioned.state(), journal);
        try {
            PlayerId actor = null;
            Command chosen = null;
            for (PlayerId seat : seats) {
                List<Command> offered = host.legalCommands(seat);
                if (!offered.isEmpty()) {
                    actor = seat;
                    chosen = GameDriver.pick(offered);
                    break;
                }
            }

            GameHost.SubmitResult result = host.submit(actor, chosen);

            GameHost.Unavailable unavailable = assertInstanceOf(GameHost.Unavailable.class, result);
            assertTrue(unavailable.fenced(),
                    "an append failure marked Journal.Fenced must classify as fenced, so CommandHandler "
                            + "answers 409 (stop, another writer owns this game) rather than 503 (retry)");
            assertEquals(0, host.watermark(), "nothing may have been published");
            assertEquals(0, journal.size());
        } finally {
            host.close();
        }
    }

    /** After a failure the host keeps working: the very same command can simply be re-submitted. */
    @Test
    void theIdenticalCommandCanBeResubmittedAfterATransientFailure() {
        Bootstrap.Provisioned provisioned = Bootstrap.twoPlayerBaseGame(4242L);
        List<PlayerId> seats = provisioned.seats();
        Journal.Seed seed = new Journal.Seed(
                TreePVector.from(seats), provisioned.ruleset(), provisioned.seed());
        ThrowingJournal journal = new ThrowingJournal(seed, 1, false);
        GameHost host = new GameHost(catalog, engine, provisioned.state(), journal);
        try {
            PlayerId actor = null;
            Command chosen = null;
            for (PlayerId seat : seats) {
                List<Command> offered = host.legalCommands(seat);
                if (!offered.isEmpty()) {
                    actor = seat;
                    chosen = GameDriver.pick(offered);
                    break;
                }
            }

            assertInstanceOf(GameHost.Unavailable.class, host.submit(actor, chosen));
            GameHost.Accepted retried = assertInstanceOf(GameHost.Accepted.class, host.submit(actor, chosen),
                    "the identical command must be safely re-submittable after a transient failure — "
                            + "nothing about it was consumed by the failed attempt");
            assertEquals(1, retried.firstSeq(),
                    "the retry must get seq 1: the failed attempt's range was rolled back, not burned");
        } finally {
            host.close();
        }
    }

    // -- helpers --

    private static long lastSeqOf(Journal journal) {
        List<Journal.Entry> entries = journal.entriesFrom(0);
        if (entries.isEmpty()) {
            return 0;
        }
        Journal.Entry last = entries.get(entries.size() - 1);
        return last.firstSeq() + last.events().size() - 1;
    }

    private static void assertGapFree(Journal journal) {
        long expected = 1;
        for (Journal.Entry entry : journal.entriesFrom(0)) {
            assertEquals(expected, entry.firstSeq(),
                    "journal seqs must form one gap-free, non-overlapping total order even across a failed append");
            expected += entry.events().size();
        }
    }

    /**
     * A {@link Journal} that records everything an {@link InMemoryJournal} would, except that the
     * <em>k</em>-th {@code append} throws instead — a definitive failure, exactly as {@link
     * Journal#append}'s contract requires (nothing is recorded for the failed call), which is the
     * precondition {@code GameHost}'s rollback is entitled to rely on.
     */
    private static final class ThrowingJournal implements Journal {

        private final Journal delegate;
        private final int failOnAppend;
        private final boolean fenced;
        private int appendsSeen;
        private long lastAttemptedFirstSeq;

        ThrowingJournal(Seed seed, int failOnAppend, boolean fenced) {
            this.delegate = new InMemoryJournal(seed);
            this.failOnAppend = failOnAppend;
            this.fenced = fenced;
        }

        int appendsSeen() {
            return appendsSeen;
        }

        int failOnAppend() {
            return failOnAppend;
        }

        long lastAttemptedFirstSeq() {
            return lastAttemptedFirstSeq;
        }

        @Override
        public Seed seed() {
            return delegate.seed();
        }

        @Override
        public void append(long firstSeq, Command command, List<Event> events) {
            appendsSeen++;
            lastAttemptedFirstSeq = firstSeq;
            if (appendsSeen == failOnAppend) {
                throw fenced ? new FencedFailure() : new TransientFailure();
            }
            delegate.append(firstSeq, command, events);
        }

        @Override
        public List<Entry> entriesFrom(long seq) {
            return delegate.entriesFrom(seq);
        }

        @Override
        public int size() {
            return delegate.size();
        }
    }

    /** Stands in for a lost connection: definitive, retryable, not fencing. */
    private static final class TransientFailure extends RuntimeException {

        private static final long serialVersionUID = 1L;

        TransientFailure() {
            super("injected transient append failure");
        }
    }

    /** Stands in for {@code persistence.JournalFencedException}, without {@code host} importing it. */
    private static final class FencedFailure extends RuntimeException implements Journal.Fenced {

        private static final long serialVersionUID = 1L;

        FencedFailure() {
            super("injected fencing append failure");
        }
    }

    /**
     * Sanity check on the double itself: it is <em>definitive</em> in the sense {@link
     * Journal#append} requires — a failed append records nothing at all, so {@code GameHost}'s
     * rollback is entitled to roll back over that seq range. If this double ever recorded a
     * partially-failed append, the main test above would be asserting against a premise the real
     * {@code PostgresJournal} is required to uphold but this stand-in did not.
     */
    @Test
    void theThrowingJournalDoubleRecordsNothingForAFailedAppend() {
        Bootstrap.Provisioned provisioned = Bootstrap.twoPlayerBaseGame(4242L);
        Journal.Seed seed = new Journal.Seed(
                TreePVector.from(provisioned.seats()), provisioned.ruleset(), provisioned.seed());
        ThrowingJournal journal = new ThrowingJournal(seed, 1, false);

        assertThrows(TransientFailure.class, () -> journal.append(1, null, List.of()));

        assertEquals(0, journal.size(), "a failed append must leave the journal untouched");
        assertTrue(journal.entriesFrom(0).isEmpty());
    }
}
