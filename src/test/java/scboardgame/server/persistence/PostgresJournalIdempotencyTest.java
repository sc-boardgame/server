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
        assertTrue(fenced.getMessage().contains(String.valueOf(first.firstSeq())),
                "the failure must name the contested seq, got: " + fenced.getMessage());

        assertEquals(1, SqlProbe.queryInt(
                        "SELECT count(*) FROM game_entry WHERE game_id = ?", fixture.gameId()),
                "the rejected append must have written nothing");
        assertEquals(first.events().size(), SqlProbe.queryInt(
                "SELECT count(*) FROM game_event WHERE game_id = ?", fixture.gameId()));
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
