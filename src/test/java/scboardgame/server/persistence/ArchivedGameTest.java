package scboardgame.server.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import engine.Engine;
import engine.EngineImpl;
import engine.catalog.Catalog;
import engine.catalog.CatalogExporter;
import engine.catalog.CatalogFixtures;
import engine.state.GameState;
import engine.state.PlayerId;
import engine.state.Ruleset;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pcollections.HashTreePSet;
import org.pcollections.TreePVector;
import scboardgame.server.ServerMain;
import scboardgame.server.bootstrap.Bootstrap;
import scboardgame.server.bootstrap.GameConfig;
import scboardgame.server.host.GameDriver;
import scboardgame.server.host.GameHost;
import scboardgame.server.host.Journal;
import scboardgame.server.stream.SseChannel;

/** <b>Skips without Docker.</b> */
class ArchivedGameTest extends PostgresTestBase {

    private static final List<PlayerId> SEATS = List.of(Bootstrap.PLAYER_ONE, Bootstrap.PLAYER_TWO);

    private final Catalog catalog = CatalogFixtures.m1Stub();
    private final Engine engine = new EngineImpl(catalog);

    private UUID gameId;
    private Journal journal;
    private GameState last;

    @BeforeEach
    void playAndFinishAGame() {
        truncateSharedTables();
        Journal.Seed seed = new Journal.Seed(
                TreePVector.from(SEATS), new Ruleset(false, HashTreePSet.empty()), 4242L);
        GameRegistry registry = new GameRegistry(sharedDatabase());
        gameId = registry.create(seed, CatalogExporter.CATALOG_SCHEMA_VERSION, BuildInfo.load());
        GameRegistry.Lease lease = registry.acquire(gameId).orElseThrow();
        journal = PostgresJournal.create(sharedDatabase(), gameId, lease.seed(), lease.epoch());
        GameHost host = new GameHost(catalog, engine,
                GameState.newGame(seed.players(), seed.ruleset(), seed.seed()), journal);
        try {
            GameDriver.driveOneFullRound(host, engine, SEATS);
            last = host.currentState();
        } finally {
            host.close();
        }
        registry.complete(gameId);
    }

    @Test
    void aFinishedGameIsReadBackWhole() {
        ArchivedGame archived = ArchivedGame.load(sharedDatabase(), gameId, engine);

        assertTrue(archived.whole());
        assertEquals(journal.entriesFrom(1), archived.entries());
        assertEquals(last, archived.last());
    }

    @Test
    void aGameEndsBeforeACommandThatNowDoesSomethingElse() throws SQLException {
        Journal.Entry changed = journal.entriesFrom(1).get(5);
        update("UPDATE game_event SET event = '{\"@kind\":\"SomethingElse\"}' WHERE game_id = ? AND seq = "
                + changed.firstSeq());

        ArchivedGame archived = ArchivedGame.load(sharedDatabase(), gameId, engine);

        assertFalse(archived.whole());
        assertEquals(journal.entriesFrom(1).subList(0, 5), archived.entries());
    }

    @Test
    void aGameEndsBeforeACommandThatIsNoLongerKnown() throws SQLException {
        Journal.Entry unknown = journal.entriesFrom(1).get(3);
        update("UPDATE game_entry SET command = '{\"@type\":\"Gone\"}' WHERE game_id = ? AND first_seq = "
                + unknown.firstSeq());

        assertEquals(3, ArchivedGame.load(sharedDatabase(), gameId, engine).entries().size());
    }

    @Test
    void aReplayServerLeavesTheStoredGameAlone() {
        String before = stored();
        PersistenceConfig shared = sharedConfig(false);
        PersistenceConfig config = new PersistenceConfig(shared.mode(), shared.url(), shared.user(),
                shared.password(), Optional.of(gameId), false, shared.statementTimeoutMs());
        ServerMain.Running running = ServerMain.start(0, 0L, SseChannel.DEFAULT_SUBSCRIBER_CAPACITY, config,
                GameConfig.fromMap(Map.of(GameConfig.REPLAY_ONLY, "true")));
        running.stop();

        assertEquals(before, stored());
    }

    private String stored() {
        return SqlProbe.queryString(
                "SELECT status || ' ' || epoch || ' ' || last_seq || ' ' || ended_at FROM game WHERE id = ?", gameId);
    }

    private void update(String sql) throws SQLException {
        sharedDatabase().inTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setObject(1, gameId);
                return statement.executeUpdate();
            }
        });
    }
}
