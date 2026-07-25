package scboardgame.server.persistence;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import engine.Engine;
import engine.EngineImpl;
import engine.ReduceResult;
import engine.catalog.Catalog;
import engine.catalog.CatalogExporter;
import engine.catalog.CatalogFixtures;
import engine.command.Command;
import engine.event.Event;
import engine.state.GameState;
import engine.state.PlayerId;
import engine.state.Ruleset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pcollections.HashTreePSet;
import org.pcollections.TreePVector;
import scboardgame.server.bootstrap.Bootstrap;
import scboardgame.server.codec.OutboundJson;
import scboardgame.server.host.GameDriver;
import scboardgame.server.host.Journal;

/**
 * Hurdle 2 (persistence/plan.md §4): an ambiguous commit must be indistinguishable from a lost one
 * <em>to the database</em>, but never to {@code append}. This drives {@code append} directly — not
 * through {@code GameHost}, which would never re-issue the same {@code firstSeq} — because the whole
 * point is what happens when the <em>same</em> append runs twice, exactly as a retry after a network
 * failure that did in fact commit would.
 *
 * <p><b>Skips without Docker.</b>
 */
class PostgresJournalIdempotencyTest extends PostgresTestBase {

    private final Catalog catalog = CatalogFixtures.m1Stub();
    private final Engine engine = new EngineImpl(catalog);

    @BeforeEach
    void isolate() {
        truncateSharedTables();
    }

    /**
     * The ambiguous-network-failure case: the retry finds its own command already stored, classifies
     * it as a success, and returns normally — one entry, one full event set, no exception.
     */
    @Test
    void appendingTwiceWithIdenticalArgumentsLeavesExactlyOneEntryAndDoesNotThrow() {
        Fixture fixture = fixture();
        Batch batch = fixture.firstBatch();

        fixture.journal().append(batch.firstSeq(), batch.command(), batch.events());
        assertDoesNotThrow(() -> fixture.journal().append(batch.firstSeq(), batch.command(), batch.events()),
                "re-appending the identical batch must resolve to SUCCESS — that is precisely the "
                        + "ambiguous-commit case retries exist for (plan.md §4 hurdle 2)");

        assertEquals(1, SqlProbe.queryInt(
                        "SELECT count(*) FROM game_entry WHERE game_id = ?", fixture.gameId()),
                "the ON CONFLICT DO NOTHING insert must leave exactly one entry row");
        assertEquals(batch.events().size(), SqlProbe.queryInt(
                        "SELECT count(*) FROM game_event WHERE game_id = ?", fixture.gameId()),
                "and exactly its own event set — no duplicates from the second attempt");
        assertEquals(batch.firstSeq() + batch.events().size() - 1, SqlProbe.queryLong(
                        "SELECT last_seq FROM game WHERE id = ?", fixture.gameId()),
                "last_seq must be the batch's last seq, not double-advanced");
        assertEquals(1, fixture.journal().size(),
                "the IN-MEMORY entry list must be idempotent too. It is what entriesFrom(0) serves "
                        + "to SSE backfill and what GameHost.resumeSeqFrom reads, so two Entry objects "
                        + "for one durable row would be read as two committed batches — a duplicate "
                        + "surfacing far from its cause.");
        assertEquals(1, fixture.journal().entriesFrom(0).size());
    }

    /** The stored events must be exactly what was handed in, seq for seq. */
    @Test
    void theStoredEventSetIsExactlyTheOneAppended() {
        Fixture fixture = fixture();
        Batch batch = fixture.firstBatch();

        fixture.journal().append(batch.firstSeq(), batch.command(), batch.events());
        fixture.journal().append(batch.firstSeq(), batch.command(), batch.events());

        List<String> stored = SqlProbe.queryStrings(
                "SELECT event::text FROM game_event WHERE game_id = ? ORDER BY seq", fixture.gameId());
        assertEquals(batch.events().size(), stored.size());
        for (int i = 0; i < batch.events().size(); i++) {
            assertTrue(PostgresJournal.jsonEquals(stored.get(i), OutboundJson.encode(batch.events().get(i)).toString()),
                    "stored event " + i + " must equal OutboundJson.encode of the event reduce emitted");
        }
    }

    /**
     * The other half of the 0-row table: a <em>different</em> command already owns this seq, which
     * can only mean another writer is live. Must throw {@link JournalFencedException} and must not
     * be retried into success.
     */
    @Test
    void appendingADifferentCommandAtAnOwnedSeqThrowsFenced() {
        Fixture fixture = fixture();
        Batch first = fixture.firstBatch();
        fixture.journal().append(first.firstSeq(), first.command(), first.events());

        Batch other = fixture.secondBatchAfter(first);
        assertTrue(!other.command().equals(first.command()),
                "this test needs two genuinely different commands to be meaningful");

        JournalFencedException fenced = assertThrows(JournalFencedException.class, () ->
                        fixture.journal().append(first.firstSeq(), other.command(), other.events()),
                "a different command at an already-owned seq means another writer owns this game");
        // Deliberately NOT contains(String.valueOf(firstSeq)): the message embeds a UUID, so
        // asserting on a bare "1" would match a hex digit somewhere in the id and could never fail.
        assertTrue(fenced.getMessage().contains("seq " + first.firstSeq() + " of game"),
                "the failure must name the contested seq in a form that cannot accidentally match "
                        + "a digit of the game UUID, got: " + fenced.getMessage());
        assertTrue(fenced.getMessage().contains("another writer is live"),
                "and must say why it is fatal rather than retryable, got: " + fenced.getMessage());

        assertEquals(1, SqlProbe.queryInt(
                        "SELECT count(*) FROM game_entry WHERE game_id = ?", fixture.gameId()),
                "the rejected append must have written nothing");
        assertEquals(first.events().size(), SqlProbe.queryInt(
                "SELECT count(*) FROM game_event WHERE game_id = ?", fixture.gameId()));
        assertEquals(1, fixture.journal().size(),
                "and must not have recorded the rejected batch in memory either");
    }

    /**
     * <b>The regression test for the F1 defect: {@code append} must not throw over a batch that is
     * durable.</b>
     *
     * <p>Reproduces the exact interleaving. Container A commits {@code firstSeq} under epoch 1 and
     * the acknowledgement is lost; a replacement container acquires epoch 2; A retries the identical
     * append. Statement 1's {@code WHERE EXISTS (epoch = 1)} now matches nothing, so it reports 0
     * rows and disambiguation runs — and finds A's own command already stored.
     *
     * <p>The batch <b>is in the permanent record</b>, so this must return normally. The earlier
     * implementation went on to re-run the {@code last_seq} update, whose {@code WHERE epoch = 1}
     * matched nothing, and threw {@code JournalFenced} — which meant the in-memory list silently lost
     * a batch that was in the archive, {@code GameHost} rolled {@code nextSeq} back over a durable
     * seq range, and the player got a 409 for a committed move.
     */
    @Test
    void aRetryOfAnAlreadyCommittedBatchSucceedsEvenAfterTheLeaseWasRevoked() {
        Fixture fixture = fixture();
        Batch batch = fixture.firstBatch();

        // Attempt 1 commits fully (standing in for "committed, then the socket died").
        fixture.journal().append(batch.firstSeq(), batch.command(), batch.events());
        long lastSeqAfterCommit = SqlProbe.queryLong(
                "SELECT last_seq FROM game WHERE id = ?", fixture.gameId());

        // A replacement container takes the lease. Our journal still holds the old epoch.
        GameRegistry.Lease replacement = new GameRegistry(sharedDatabase())
                .acquire(fixture.gameId()).orElseThrow();
        assertTrue(replacement.epoch() > fixture.journal().epoch(),
                "the replacement must genuinely have fenced our journal out");

        // The retry. This is the assertion the defect broke.
        assertDoesNotThrow(() -> fixture.journal().append(batch.firstSeq(), batch.command(), batch.events()),
                "a batch that is DURABLE must be reported as committed, even though this container "
                        + "has since been fenced. Throwing here breaks the definitive-append contract "
                        + "GameHost's seq rollback depends on: it would roll back over a seq range "
                        + "that is in the permanent record.");

        assertEquals(1, SqlProbe.queryInt(
                        "SELECT count(*) FROM game_entry WHERE game_id = ?", fixture.gameId()),
                "and must not have written anything further");
        assertEquals(lastSeqAfterCommit, SqlProbe.queryLong(
                        "SELECT last_seq FROM game WHERE id = ?", fixture.gameId()),
                "last_seq must be untouched — the already-committed path skips statement 3 entirely");
        assertEquals(1, fixture.journal().size(),
                "the in-memory list must hold the batch exactly once");
    }

    /**
     * The other half of that behavior: being durable-and-fenced is not a licence to keep writing.
     * The fencing must surface on the <em>next</em> append — the "discovered on its next write, no
     * heartbeat needed" design.
     */
    @Test
    void theFencingStillSurfacesOnTheNextAppendAfterAnAlreadyCommittedRetry() {
        Fixture fixture = fixture();
        Batch first = fixture.firstBatch();
        fixture.journal().append(first.firstSeq(), first.command(), first.events());
        new GameRegistry(sharedDatabase()).acquire(fixture.gameId()).orElseThrow();

        // The retry of the durable batch succeeds (previous test), ...
        fixture.journal().append(first.firstSeq(), first.command(), first.events());

        // ... but the next, genuinely new batch must not.
        Batch second = fixture.secondBatchAfter(first);
        assertThrows(JournalFencedException.class,
                () -> fixture.journal().append(second.firstSeq(), second.command(), second.events()),
                "a fenced container must be stopped at its next real write");
        assertEquals(1, SqlProbe.queryInt(
                "SELECT count(*) FROM game_entry WHERE game_id = ?", fixture.gameId()));
    }

    // -- fixture --

    record Batch(long firstSeq, Command command, List<Event> events, GameState next) {
    }

    record Fixture(UUID gameId, PostgresJournal journal, GameState initial, List<PlayerId> seats, Engine engine) {

        /** The first real command of the game, reduced but deliberately NOT routed through GameHost. */
        Batch firstBatch() {
            return reduceOne(initial, 1);
        }

        /** A second, genuinely different command, reduced from the state the first one produced. */
        Batch secondBatchAfter(Batch first) {
            return reduceOne(first.next(), first.firstSeq() + first.events().size());
        }

        private Batch reduceOne(GameState state, long firstSeq) {
            for (PlayerId seat : seats) {
                List<Command> offered = engine.legalCommands(state, seat);
                if (offered.isEmpty()) {
                    continue;
                }
                Command chosen = GameDriver.pick(offered);
                if (engine.reduce(state, chosen) instanceof ReduceResult.Reduced reduced) {
                    return new Batch(firstSeq, chosen, reduced.events(), reduced.state());
                }
            }
            throw new IllegalStateException("no seat had a reducible command at seq " + firstSeq);
        }
    }

    private Fixture fixture() {
        List<PlayerId> seats = List.of(Bootstrap.PLAYER_ONE, Bootstrap.PLAYER_TWO);
        Journal.Seed seed = new Journal.Seed(
                TreePVector.from(seats), new Ruleset(false, HashTreePSet.empty()), 4242L);
        GameRegistry registry = new GameRegistry(sharedDatabase());
        UUID gameId = registry.create(seed, CatalogExporter.CATALOG_SCHEMA_VERSION, BuildInfo.load());
        GameRegistry.Lease lease = registry.acquire(gameId).orElseThrow();
        PostgresJournal journal = PostgresJournal.create(sharedDatabase(), gameId, lease.seed(), lease.epoch());
        return new Fixture(gameId, journal,
                GameState.newGame(seed.players(), seed.ruleset(), seed.seed()), seats, engine);
    }
}
