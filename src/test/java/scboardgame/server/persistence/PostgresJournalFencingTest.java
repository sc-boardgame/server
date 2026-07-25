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
import scboardgame.server.host.GameDriver;
import scboardgame.server.host.Journal;

/**
 * Hurdle 3 (persistence/plan.md §4): two containers can be live for one game, because a manager can
 * decide a container died when it had not. The {@code epoch} column turns that from silent
 * corruption into a clean, immediate error for the loser — discovered on its <b>next write</b>, with
 * no heartbeat.
 *
 * <p><b>Skips without Docker.</b>
 */
class PostgresJournalFencingTest extends PostgresTestBase {

    private final Catalog catalog = CatalogFixtures.m1Stub();
    private final Engine engine = new EngineImpl(catalog);

    @BeforeEach
    void isolate() {
        truncateSharedTables();
    }

    /**
     * The headline case: two journals on one {@code game_id}, the second acquiring a higher epoch.
     * The first's next append must fail fenced and write nothing, while the second's succeeds.
     */
    @Test
    void theFencedJournalFailsAndWritesNothingWhileTheNewOneSucceeds() {
        Fixture fixture = fixture();
        GameRegistry registry = new GameRegistry(sharedDatabase());

        PostgresJournal first = PostgresJournal.create(
                sharedDatabase(), fixture.gameId(), fixture.seed(), fixture.epoch());

        // A second container starts on the same game — the ordinary "manager thinks it died" path.
        GameRegistry.Lease second = registry.acquire(fixture.gameId()).orElseThrow();
        assertEquals(fixture.epoch() + 1, second.epoch(),
                "the second container's acquire must bump the epoch, fencing the first out");
        PostgresJournal loser = first;
        PostgresJournal winner = PostgresJournal.create(
                sharedDatabase(), fixture.gameId(), second.seed(), second.epoch());

        Batch batch = fixture.firstBatch();

        JournalFencedException fenced = assertThrows(JournalFencedException.class, () ->
                        loser.append(batch.firstSeq(), batch.command(), batch.events()),
                "the fenced container must discover it on its very next write");
        assertTrue(fenced.getMessage().contains("epoch"),
                "the failure must explain that the epoch lease was revoked, got: " + fenced.getMessage());

        assertEquals(0, SqlProbe.queryInt(
                        "SELECT count(*) FROM game_entry WHERE game_id = ?", fixture.gameId()),
                "the fenced append must have written NOTHING — not a partial entry, not an event");
        assertEquals(0, SqlProbe.queryInt(
                "SELECT count(*) FROM game_event WHERE game_id = ?", fixture.gameId()));

        assertDoesNotThrow(() -> winner.append(batch.firstSeq(), batch.command(), batch.events()),
                "the container that actually holds the lease must be entirely unaffected");
        assertEquals(1, SqlProbe.queryInt(
                "SELECT count(*) FROM game_entry WHERE game_id = ?", fixture.gameId()));
        assertEquals(second.epoch(), SqlProbe.queryInt(
                        "SELECT epoch FROM game_entry WHERE game_id = ? AND first_seq = ?",
                        fixture.gameId(), batch.firstSeq()),
                "the entry must be stamped with the epoch of the container that actually wrote it");
    }

    /** A fenced container stays fenced: retrying does not eventually succeed. */
    @Test
    void aFencedJournalStaysFencedOnEveryFurtherAttempt() {
        Fixture fixture = fixture();
        PostgresJournal loser = PostgresJournal.create(
                sharedDatabase(), fixture.gameId(), fixture.seed(), fixture.epoch());
        new GameRegistry(sharedDatabase()).acquire(fixture.gameId()).orElseThrow();

        Batch batch = fixture.firstBatch();
        for (int attempt = 1; attempt <= 3; attempt++) {
            assertThrows(JournalFencedException.class,
                    () -> loser.append(batch.firstSeq(), batch.command(), batch.events()),
                    "attempt " + attempt + ": a fencing failure is fatal, never eventually-consistent");
        }
        assertEquals(0, SqlProbe.queryInt(
                "SELECT count(*) FROM game_entry WHERE game_id = ?", fixture.gameId()));
    }

    /** An epoch bumped by something other than acquire (e.g. a manual operator fix) fences just the same. */
    @Test
    void aRawEpochBumpBehindTheJournalAlsoFencesIt() {
        Fixture fixture = fixture();
        PostgresJournal journal = PostgresJournal.create(
                sharedDatabase(), fixture.gameId(), fixture.seed(), fixture.epoch());
        Batch first = fixture.firstBatch();
        journal.append(first.firstSeq(), first.command(), first.events());

        SqlProbe.update("UPDATE game SET epoch = epoch + 5 WHERE id = ?", fixture.gameId());

        Batch second = fixture.secondBatchAfter(first);
        assertThrows(JournalFencedException.class,
                () -> journal.append(second.firstSeq(), second.command(), second.events()));
        assertEquals(1, SqlProbe.queryInt(
                        "SELECT count(*) FROM game_entry WHERE game_id = ?", fixture.gameId()),
                "only the pre-fencing entry may exist");
    }

    // -- fixture (mirrors PostgresJournalIdempotencyTest's, kept local so each test class is readable alone) --

    record Batch(long firstSeq, Command command, List<Event> events, GameState next) {
    }

    record Fixture(UUID gameId, int epoch, Journal.Seed seed, GameState initial,
                   List<PlayerId> seats, Engine engine) {

        Batch firstBatch() {
            return reduceOne(initial, 1);
        }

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
        return new Fixture(gameId, lease.epoch(), lease.seed(),
                GameState.newGame(seed.players(), seed.ruleset(), seed.seed()), seats, engine);
    }
}
