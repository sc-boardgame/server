package scboardgame.server.persistence;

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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pcollections.HashTreePSet;
import org.pcollections.TreePVector;
import scboardgame.server.bootstrap.Bootstrap;
import scboardgame.server.host.GameDriver;
import scboardgame.server.host.Journal;

/**
 * The atomicity half of "{@code append} is definitive": a failure struck <em>between</em> the entry
 * insert and the event insert must leave <b>neither</b> committed (persistence/plan.md P2 "Tests to
 * write" → {@code AppendAtomicityTest}).
 *
 * <p>A half-committed batch would be the worst outcome available here. The entry row is what the
 * fold reads, so an entry without its events is an archive that silently lost what happened; worse,
 * the entry's presence makes the seq <em>look</em> claimed, so {@code GameHost}'s rollback would
 * hand the same seq to the next command while a durable row already holds it.
 *
 * <h2>How the failure is injected</h2>
 * With a {@code BEFORE INSERT} trigger on {@code game_event} that raises — deliberately, rather than
 * a seam in {@code PostgresJournal}. Production code with a fault-injection hook in it can be tested
 * into a shape it never actually runs in; a trigger fails the real, unmodified statement 2 inside
 * the real transaction, which is exactly the scenario being claimed. Its {@code SQLState} is {@code
 * P0001} (raise_exception), which {@code SqlErrors.isRetryable} correctly classifies as
 * non-retryable, so the failure is definitive on the first attempt rather than retried three times.
 *
 * <p><b>Skips without Docker.</b>
 */
class AppendAtomicityTest extends PostgresTestBase {

    private static final String INSTALL_FAILING_TRIGGER = """
            CREATE OR REPLACE FUNCTION scbg_test_fail_event_insert() RETURNS trigger AS $$
            BEGIN
                RAISE EXCEPTION 'injected failure between the entry insert and the event insert';
            END;
            $$ LANGUAGE plpgsql;
            CREATE TRIGGER scbg_test_fail_events BEFORE INSERT ON game_event
                FOR EACH ROW EXECUTE FUNCTION scbg_test_fail_event_insert();
            """;

    private static final String REMOVE_FAILING_TRIGGER =
            "DROP TRIGGER IF EXISTS scbg_test_fail_events ON game_event";

    private final Catalog catalog = CatalogFixtures.m1Stub();
    private final Engine engine = new EngineImpl(catalog);

    @BeforeEach
    void isolate() {
        truncateSharedTables();
        SqlProbe.execute(REMOVE_FAILING_TRIGGER);
    }

    @AfterEach
    void removeTrigger() {
        // Must run even on failure: the trigger lives on the SHARED database, so leaving it behind
        // would break every other DB-backed test class in the suite.
        SqlProbe.execute(REMOVE_FAILING_TRIGGER);
    }

    @Test
    void aFailureBetweenTheEntryAndTheEventsCommitsNeither() {
        Fixture fixture = fixture();
        Batch batch = fixture.firstBatch();
        assertTrue(!batch.events().isEmpty(), "the batch must actually carry events to be meaningful");

        SqlProbe.execute(INSTALL_FAILING_TRIGGER);

        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> fixture.journal().append(batch.firstSeq(), batch.command(), batch.events()),
                "a failed event insert must fail the whole append, definitively");
        assertTrue(!(failure instanceof JournalFencedException),
                "an injected I/O failure is transient, not a fencing failure — misclassifying it "
                        + "would take a healthy game down instead of letting the command be retried");

        assertEquals(0, SqlProbe.queryInt(
                        "SELECT count(*) FROM game_entry WHERE game_id = ?", fixture.gameId()),
                "THE ASSERTION: the entry insert must have been rolled back with the events. A "
                        + "surviving entry row would make the seq look claimed while nothing recorded "
                        + "what happened, and GameHost's rollback would then reissue that same seq.");
        assertEquals(0, SqlProbe.queryInt(
                "SELECT count(*) FROM game_event WHERE game_id = ?", fixture.gameId()));
        assertEquals(0, SqlProbe.queryLong("SELECT last_seq FROM game WHERE id = ?", fixture.gameId()),
                "the progress marker must not have advanced either");
        assertEquals(0, fixture.journal().size(),
                "and nothing may have been added to the in-memory entry list SSE backfill serves from");
    }

    /** Having failed definitively, the identical append must then succeed once the fault clears. */
    @Test
    void theSameAppendSucceedsCleanlyOnceTheInjectedFailureIsRemoved() {
        Fixture fixture = fixture();
        Batch batch = fixture.firstBatch();

        SqlProbe.execute(INSTALL_FAILING_TRIGGER);
        assertThrows(RuntimeException.class,
                () -> fixture.journal().append(batch.firstSeq(), batch.command(), batch.events()));
        SqlProbe.execute(REMOVE_FAILING_TRIGGER);

        fixture.journal().append(batch.firstSeq(), batch.command(), batch.events());

        assertEquals(1, SqlProbe.queryInt(
                "SELECT count(*) FROM game_entry WHERE game_id = ?", fixture.gameId()));
        assertEquals(batch.events().size(), SqlProbe.queryInt(
                        "SELECT count(*) FROM game_event WHERE game_id = ?", fixture.gameId()),
                "the retry must write the FULL event set — the failed attempt left no partial state "
                        + "for it to trip over");
        assertEquals(1, fixture.journal().size());
    }

    // -- fixture --

    record Batch(long firstSeq, Command command, List<Event> events) {
    }

    record Fixture(UUID gameId, PostgresJournal journal, GameState initial,
                   List<PlayerId> seats, Engine engine) {

        Batch firstBatch() {
            for (PlayerId seat : seats) {
                List<Command> offered = engine.legalCommands(initial, seat);
                if (offered.isEmpty()) {
                    continue;
                }
                Command chosen = GameDriver.pick(offered);
                if (engine.reduce(initial, chosen) instanceof ReduceResult.Reduced reduced) {
                    return new Batch(1, chosen, reduced.events());
                }
            }
            throw new IllegalStateException("no seat had a reducible opening command");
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
