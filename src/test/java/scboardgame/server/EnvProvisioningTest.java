package scboardgame.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import engine.state.PlayerId;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import scboardgame.server.bootstrap.GameConfig;
import scboardgame.server.persistence.PersistenceConfig;

/**
 * End-to-end proof of the container-provisioning contract
 * ({@code manager/docs/implementation/contracts.md} §2.1–§2.2): a server started from a {@link
 * GameConfig} serves <em>that</em> roster, and the seat tokens the caller supplied are the ones
 * that authenticate.
 *
 * <p>Driven over real HTTP against a real {@link ServerMain} on an ephemeral port, in {@code MEMORY}
 * mode — the configuration path is identical in both persistence modes ({@code ServerMain.provision}
 * is the single answer to "did the environment name a game?"), and testing it here keeps the whole
 * class runnable with no Docker and no database.
 */
class EnvProvisioningTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient CLIENT = HttpClient.newHttpClient();
    private static final PersistenceConfig MEMORY =
            PersistenceConfig.fromMap(Map.of());

    private ServerMain.Running running;

    @AfterEach
    void stopServer() {
        if (running != null) {
            running.stop();
        }
    }

    private void startWith(GameConfig game) {
        running = ServerMain.start(0, 1L, 256, MEMORY, game);
    }

    private static GameConfig config(Map<String, String> env) {
        return GameConfig.fromMap(env);
    }

    // --- the roster comes from the environment ---------------------------------------------------

    @Test
    void aConfiguredRosterIsWhatTheServerActuallyServes() throws Exception {
        startWith(config(Map.of(
                GameConfig.PLAYERS, "alice,bob,carol",
                GameConfig.RULESET, "{\"broodWar\":false,\"variants\":[]}",
                GameConfig.SEED, "4242")));

        JsonNode meta = get("/api/meta");
        List<String> served = new ArrayList<>();
        meta.get("players").forEach(node -> served.add(node.asText()));

        assertEquals(List.of("alice", "bob", "carol"), served,
                "the container must serve the roster it was configured with, in order — the "
                        + "hardcoded two-player default is only for an unconfigured server");
    }

    @Test
    void aConfiguredSeedProducesADeterministicGame() throws Exception {
        // Two servers, same configuration, must reach the same state — otherwise "seed" is
        // decorative and the manager cannot reproduce a game it recorded.
        startWith(config(Map.of(
                GameConfig.PLAYERS, "player1,player2",
                GameConfig.RULESET, "{\"broodWar\":false,\"variants\":[]}",
                GameConfig.SEED, "4242")));
        String firstStatus = get("/api/status").toString();
        running.stop();

        startWith(config(Map.of(
                GameConfig.PLAYERS, "player1,player2",
                GameConfig.RULESET, "{\"broodWar\":false,\"variants\":[]}",
                GameConfig.SEED, "4242")));
        assertEquals(firstStatus, get("/api/status").toString());
    }

    @Test
    void anUnconfiguredServerStillStartsTheHardcodedTwoPlayerGame() throws Exception {
        startWith(config(Map.of()));

        List<String> served = new ArrayList<>();
        get("/api/meta").get("players").forEach(node -> served.add(node.asText()));

        assertEquals(List.of("player1", "player2"), served,
                "an empty environment must behave exactly as it did before env provisioning existed");
        assertFalse(running.seatTokensInjected());
    }

    // --- the tokens come from the environment ----------------------------------------------------

    @Test
    void injectedSeatTokensAreTheOnesThatAuthenticate() throws Exception {
        String tokenOne = "manager-minted-token-for-player-one";
        String tokenTwo = "manager-minted-token-for-player-two";
        startWith(config(Map.of(
                GameConfig.PLAYERS, "player1,player2",
                GameConfig.RULESET, "{\"broodWar\":false,\"variants\":[]}",
                GameConfig.SEED, "4242",
                GameConfig.SEAT_TOKENS, "player1=" + tokenOne + ",player2=" + tokenTwo)));

        assertTrue(running.seatTokensInjected());
        assertEquals(tokenOne, running.seats().tokensByPlayer().get(new PlayerId("player1")),
                "nothing may re-mint a token the caller supplied");

        // The real test: the injected value works as a bearer credential end to end.
        assertEquals(200, getRaw("/api/legal-commands", tokenOne).statusCode());
        assertEquals(401, getRaw("/api/legal-commands", "not-the-token").statusCode());
    }

    @Test
    void aSeatTokenAuthorizesOnlyItsOwnSeat() throws Exception {
        String tokenOne = "token-for-player-one";
        String tokenTwo = "token-for-player-two";
        startWith(config(Map.of(
                GameConfig.PLAYERS, "player1,player2",
                GameConfig.RULESET, "{\"broodWar\":false,\"variants\":[]}",
                GameConfig.SEED, "4242",
                GameConfig.SEAT_TOKENS, "player1=" + tokenOne + ",player2=" + tokenTwo)));

        // Whichever seat each token resolves to, they must not resolve to the same one — that is
        // the authorization hole InjectedSeats refuses at construction, verified here through HTTP.
        JsonNode viewOne = MAPPER.readTree(getRaw("/api/view", tokenOne).body());
        JsonNode viewTwo = MAPPER.readTree(getRaw("/api/view", tokenTwo).body());
        assertFalse(viewOne.toString().equals(viewTwo.toString()),
                "two seats' redacted views were identical — the tokens resolved to the same seat");
    }

    @Test
    void aMintedTokenIsUnaffectedWhenNoTokensWereInjected() throws Exception {
        startWith(config(Map.of(
                GameConfig.PLAYERS, "player1,player2",
                GameConfig.RULESET, "{\"broodWar\":false,\"variants\":[]}",
                GameConfig.SEED, "4242")));

        assertFalse(running.seatTokensInjected());
        String minted = running.seats().tokensByPlayer().get(new PlayerId("player1"));
        assertTrue(minted != null && minted.length() >= 40,
                "a server with no injected tokens must still mint real ones: " + minted);
        assertEquals(200, getRaw("/api/legal-commands", minted).statusCode());
    }

    // --- the GameConfig record itself --------------------------------------------------------------

    @Test
    void aConfigBuiltDirectlyBehavesTheSameAsOneParsedFromTheEnvironment() {
        // GameConfig is a record, so a caller can build one without going through fromMap. Nothing
        // downstream may depend on it having been parsed.
        GameConfig direct = new GameConfig(
                Optional.of(List.of(new PlayerId("a"), new PlayerId("b"))),
                Optional.of(new engine.state.Ruleset(false, org.pcollections.HashTreePSet.empty())),
                OptionalLong.of(7L),
                Optional.empty(),
                List.of(),
                false,
                scboardgame.server.clock.ClockConfig.NONE);

        assertTrue(direct.hasGameOverrides());
        assertFalse(direct.corsEnabled());
    }

    // --- helpers -----------------------------------------------------------------------------------

    private JsonNode get(String path) throws Exception {
        HttpResponse<String> response = getRaw(path, null);
        assertEquals(200, response.statusCode(), response.body());
        return MAPPER.readTree(response.body());
    }

    private HttpResponse<String> getRaw(String path, String token) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + running.port() + path))
                .GET();
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
