package scboardgame.server.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import engine.state.PlayerId;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import scboardgame.server.ServerMain;
import scboardgame.server.bootstrap.GameConfig;

/**
 * The manager's provisioning round trip against a real PostgreSQL: a container handed a
 * <em>brand-new</em> {@code SCBG_GAME_ID} creates its own {@code game} row from its {@code SCBG_*}
 * configuration, a restart at the same id resumes it, and a container whose configuration
 * contradicts an existing row refuses to start.
 *
 * <h2>Why this is the load-bearing test of the whole deployment</h2>
 *
 * Before create-or-resume existed, a present {@code SCBG_GAME_ID} meant "resume", and {@code
 * GameRegistry.acquire} returns empty for an id with no row — so the natural manager flow (generate
 * a uuid, put it in the chart's values, start a pod) produced a container that <b>refused to
 * boot</b>, with a message about a game that "cannot be acquired". Every game the manager ever
 * creates goes down this path, so it is worth an integration test rather than a unit one.
 *
 * <p><b>Skips without Docker</b>, like every {@link PostgresTestBase} subclass.
 */
class ManagerProvisioningTest extends PostgresTestBase {

    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    private ServerMain.Running running;

    @BeforeEach
    void isolate() {
        truncateSharedTables();
    }

    @AfterEach
    void stopServer() {
        if (running != null) {
            running.stop();
            running = null;
        }
    }

    /**
     * A PersistenceConfig pointing at the shared test database, with a caller-chosen game id.
     * {@code migrate=false}: {@link #sharedDatabase()} has already migrated the schema, and these
     * containers are standing in for production ones, which validate rather than migrate.
     */
    private PersistenceConfig postgres(UUID gameId) {
        sharedDatabase(); // force the one-time migration before any "container" validates against it
        PersistenceConfig base = sharedConfig(false);
        return new PersistenceConfig(base.mode(), base.url(), base.user(), base.password(),
                Optional.ofNullable(gameId), base.migrate(), base.statementTimeoutMs());
    }

    private static GameConfig gameConfig(String players, long seed, String seatTokens) {
        Map<String, String> env = new HashMap<>();
        env.put(GameConfig.PLAYERS, players);
        env.put(GameConfig.RULESET, "{\"broodWar\":false,\"variants\":[]}");
        env.put(GameConfig.SEED, Long.toString(seed));
        if (seatTokens != null) {
            env.put(GameConfig.SEAT_TOKENS, seatTokens);
        }
        return GameConfig.fromMap(env);
    }

    // --- create ---------------------------------------------------------------------------------

    @Test
    void aContainerHandedAFreshGameIdCreatesTheRowItselfAndStarts() throws Exception {
        UUID gameId = UUID.randomUUID();

        running = ServerMain.start(0, 1L, 256, postgres(gameId), gameConfig("alice,bob,carol", 4242L, null));

        assertEquals(gameId.toString(), running.gameId());
        assertEquals("ACTIVE", SqlProbe.queryString("SELECT status FROM game WHERE id = ?", gameId),
                "the container creates the row PROVISIONING then immediately acquires it");
        assertEquals(List.of("alice", "bob", "carol"), servedRoster(),
                "the row must have been written from SCBG_PLAYERS, not from the hardcoded default");
    }

    @Test
    void theCreatedRowCarriesTheConfiguredSeedSoTheGameIsReproducible() {
        UUID gameId = UUID.randomUUID();

        running = ServerMain.start(0, 999L, 256, postgres(gameId), gameConfig("player1,player2", 4242L, null));

        assertEquals(4242L, SqlProbe.queryLong("SELECT seed FROM game WHERE id = ?", gameId),
                "SCBG_SEED must win over the process's fallback seed — a row stamped with the "
                        + "fallback would be a game the manager cannot reproduce from its own records");
    }

    @Test
    void withNoGameIdTheContainerStillProvisionsAFreshGameOfItsOwn() {
        // The docker-compose / standalone path, unchanged: no SCBG_GAME_ID means "mint one".
        running = ServerMain.start(0, 1L, 256, postgres(null), gameConfig("player1,player2", 4242L, null));

        UUID minted = UUID.fromString(running.gameId());
        assertEquals("ACTIVE", SqlProbe.queryString("SELECT status FROM game WHERE id = ?", minted));
    }

    // --- resume ----------------------------------------------------------------------------------

    @Test
    void restartingAtTheSameIdResumesRatherThanCreatingASecondGame() throws Exception {
        UUID gameId = UUID.randomUUID();
        GameConfig config = gameConfig("alice,bob", 4242L, null);

        running = ServerMain.start(0, 1L, 256, postgres(gameId), config);
        int firstEpoch = SqlProbe.queryInt("SELECT epoch FROM game WHERE id = ?", gameId);
        running.stop();

        running = ServerMain.start(0, 1L, 256, postgres(gameId), config);

        assertEquals(1, SqlProbe.queryInt("SELECT count(*) FROM game WHERE id = ?", gameId),
                "a restart must not insert a second row");
        assertTrue(SqlProbe.queryInt("SELECT epoch FROM game WHERE id = ?", gameId) > firstEpoch,
                "each acquire fences the previous container by bumping the epoch");
        assertEquals(List.of("alice", "bob"), servedRoster());
    }

    @Test
    void injectedTokensSurviveARestartWhichIsTheWholePointOfInjectingThem() throws Exception {
        // InMemorySeats mints fresh tokens in every container, so a resumed game normally hands out
        // DIFFERENT seat tokens and a connected client gets 401 from the replacement. Injected
        // tokens are what closes that gap — assert it end to end rather than by reasoning.
        UUID gameId = UUID.randomUUID();
        String tokens = "alice=alice-token-value,bob=bob-token-value";
        GameConfig config = gameConfig("alice,bob", 4242L, tokens);

        running = ServerMain.start(0, 1L, 256, postgres(gameId), config);
        assertEquals(200, authed("/api/legal-commands", "alice-token-value").statusCode());
        running.stop();

        running = ServerMain.start(0, 1L, 256, postgres(gameId), config);
        assertEquals(200, authed("/api/legal-commands", "alice-token-value").statusCode(),
                "the token a player already holds must keep working across a container restart");
    }

    @Test
    void aMintedTokenDoesNotSurviveARestartAndThatIsStillTrue() throws Exception {
        // The documented pre-existing behavior, pinned so that adding injection did not
        // accidentally change the non-injected path.
        UUID gameId = UUID.randomUUID();
        GameConfig config = gameConfig("alice,bob", 4242L, null);

        running = ServerMain.start(0, 1L, 256, postgres(gameId), config);
        String before = running.seats().tokensByPlayer().get(new PlayerId("alice"));
        running.stop();

        running = ServerMain.start(0, 1L, 256, postgres(gameId), config);
        String after = running.seats().tokensByPlayer().get(new PlayerId("alice"));

        assertNotEquals(before, after,
                "without injection each container still mints its own tokens — documented on ServerMain");
        assertEquals(401, authed("/api/legal-commands", before).statusCode());
    }

    // --- drift -------------------------------------------------------------------------------------

    @Test
    void aContainerWhoseRosterContradictsTheExistingRowRefusesToStart() {
        UUID gameId = UUID.randomUUID();
        running = ServerMain.start(0, 1L, 256, postgres(gameId), gameConfig("alice,bob", 4242L, null));
        running.stop();
        running = null;

        // The manager now thinks this game has three seats. The row says two. Serving it anyway
        // would hand out one seat token that 401s and no explanation anywhere.
        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> ServerMain.start(0, 1L, 256, postgres(gameId),
                        gameConfig("alice,bob,carol", 4242L, null)));

        String message = rootCauseMessage(thrown);
        assertTrue(message.contains("different roster"), message);
        assertTrue(message.contains("carol"), message);
    }

    @Test
    void aResumeWithNoRosterConfiguredIsAllowedAndTakesTheRowsRoster() throws Exception {
        // An operator restarting a container by hand with only SCBG_GAME_ID set is a legitimate
        // flow; there is nothing to contradict, so the row simply wins.
        UUID gameId = UUID.randomUUID();
        running = ServerMain.start(0, 1L, 256, postgres(gameId), gameConfig("alice,bob", 4242L, null));
        running.stop();

        running = ServerMain.start(0, 1L, 256, postgres(gameId), GameConfig.fromMap(Map.of()));

        assertEquals(List.of("alice", "bob"), servedRoster());
    }

    // --- helpers ------------------------------------------------------------------------------------

    private List<String> servedRoster() throws Exception {
        HttpResponse<String> response = CLIENT.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + running.port() + "/api/meta")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        List<String> players = new ArrayList<>();
        scboardgame.server.codec.OutboundJson.mapper().readTree(response.body())
                .get("players").forEach(node -> players.add(node.asText()));
        return players;
    }

    private HttpResponse<String> authed(String path, String token) throws Exception {
        return CLIENT.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + running.port() + path))
                        .header("Authorization", "Bearer " + token)
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /** ServerMain wraps startup failures, so the interesting message is not always on the top throwable. */
    private static String rootCauseMessage(Throwable thrown) {
        StringBuilder all = new StringBuilder();
        for (Throwable t = thrown; t != null; t = t.getCause()) {
            all.append(t.getMessage()).append(" | ");
        }
        return all.toString();
    }
}
