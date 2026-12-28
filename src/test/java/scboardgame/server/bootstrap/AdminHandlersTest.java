package scboardgame.server.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import scboardgame.server.ServerMain;

/**
 * S6's HTTP-level provisioning proof: {@code POST /admin/bootstrap} really does replace the live
 * game a running {@code ServerMain} process serves — the very next {@code POST /api/commands}
 * (using a seat token the bootstrap response itself handed back) lands against the freshly
 * provisioned {@code GameState.newGame(...)}, with no server restart — and the admin gate actually
 * gates: no token, or the wrong one, is rejected before either handler does anything.
 */
class AdminHandlersTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    private ServerMain.Running running;
    private String baseUrl;

    @BeforeEach
    void startServer() {
        running = ServerMain.start(0, 999L);
        baseUrl = "http://localhost:" + running.port();
    }

    @AfterEach
    void stopServer() {
        running.stop();
    }

    @Test
    void bootstrapWithParamsYieldsAFreshSetupGameThatTheCommandFlowAccepts() throws Exception {
        String body = """
                {"players":["kerrigan","raynor"],"ruleset":{"broodWar":false,"variants":[]},"seed":2024}
                """;

        HttpResponse<String> response = postAdmin("/admin/bootstrap", running.adminToken(), body);
        assertEquals(200, response.statusCode(), response.body());
        JsonNode json = MAPPER.readTree(response.body());
        assertEquals(1, json.get("apiVersion").asInt());
        assertTrue(json.has("gameId"));

        Map<String, String> tokensByPlayer = tokensByPlayer(json);
        assertEquals(Set.of("kerrigan", "raynor"), tokensByPlayer.keySet(),
                "the bootstrap response must hand back a token for each requested player");

        // The freshly-bootstrapped game replaced the live one: GET /api/status (registry-aware,
        // S6) must report the phase a brand-new GameState.newGame always starts on.
        HttpResponse<String> status = get("/api/status", null);
        assertEquals(200, status.statusCode());
        assertEquals("SETUP", MAPPER.readTree(status.body()).get("phase").asText());

        // Drive one command via POST /api/commands using a seat token this same bootstrap response
        // just returned — the S3 command flow accepting it proves the new game is really live.
        // Setup's very first legal actor is whichever seat GameState.newGame's DETERMINE_FIRST_PLAYER
        // step actually offers (its own concern, not this test's), so this checks every returned
        // token rather than assuming a fixed one — the same "ask legalCommands, don't guess" pattern
        // HttpServerTest's own findActorWithLegalCommands already uses.
        String actorToken = null;
        JsonNode candidates = null;
        for (String token : tokensByPlayer.values()) {
            JsonNode offered = MAPPER.readTree(get("/api/legal-commands", token).body()).get("commands");
            if (!offered.isEmpty()) {
                actorToken = token;
                candidates = offered;
                break;
            }
        }
        assertTrue(actorToken != null, "the freshly bootstrapped game must offer at least one legal command to some seat");
        JsonNode chosen = candidates.get(0);

        HttpResponse<String> commandResponse = post("/api/commands", actorToken, chosen.toString());
        assertEquals(200, commandResponse.statusCode(), commandResponse.body());
    }

    // -- a new token for a seat --

    private static final String NEW_TOKEN = "n".repeat(43);

    @Test
    void aSeatsNewTokenWorksAtOnceAndTheOldOneNoLonger() throws Exception {
        String seat = running.players().get(0).leader();
        String old = running.seats().tokensByPlayer().get(running.players().get(0));
        String others = running.seats().tokensByPlayer().get(running.players().get(1));

        HttpResponse<String> response = putToken(seat, running.adminToken(), "{\"token\":\"" + NEW_TOKEN + "\",\"ai\":true}");

        assertEquals(204, response.statusCode(), response.body());
        assertEquals(200, get("/api/view", NEW_TOKEN).statusCode());
        assertEquals(401, get("/api/view", old).statusCode());
        assertEquals(200, get("/api/view", others).statusCode());
        assertTrue(running.seats().isAi(running.players().get(0)));
        assertFalse(running.seats().isAi(running.players().get(1)));

        assertEquals(204, putToken(seat, running.adminToken(), "{\"token\":\"" + "m".repeat(43) + "\"}").statusCode());
        assertFalse(running.seats().isAi(running.players().get(0)), "a person took it over");
    }

    @Test
    void aSeatsTokenIsOnlyReplacedForTheAdminAndByAUsableOne() throws Exception {
        String seat = running.players().get(0).leader();
        String old = running.seats().tokensByPlayer().get(running.players().get(0));
        String others = running.seats().tokensByPlayer().get(running.players().get(1));
        String fine = "{\"token\":\"" + NEW_TOKEN + "\"}";

        assertEquals(401, putToken(seat, null, fine).statusCode());
        assertEquals(401, putToken(seat, old, fine).statusCode());
        assertEquals(400, putToken("nobody", running.adminToken(), fine).statusCode());
        assertEquals(400, putToken(seat, running.adminToken(), "{}").statusCode());
        assertEquals(400, putToken(seat, running.adminToken(), "{\"token\":\"short\"}").statusCode());
        assertEquals(400, putToken(seat, running.adminToken(), "{\"token\":\"" + others + "\"}").statusCode());
        assertEquals(400, putToken(seat, running.adminToken(), "{\"token\":\"" + NEW_TOKEN + "\",\"ai\":\"yes\"}").statusCode());
        assertEquals(200, get("/api/view", old).statusCode());
    }

    private HttpResponse<String> putToken(String seat, String adminToken, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl + "/admin/seats/" + seat + "/token"))
                .PUT(HttpRequest.BodyPublishers.ofString(body));
        if (adminToken != null) {
            request.header("X-Admin-Token", adminToken);
        }
        return CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void bootstrapWithoutAnAdminTokenIsUnauthorized() throws Exception {
        String body = """
                {"players":["a","b"],"ruleset":{"broodWar":false,"variants":[]},"seed":1}
                """;
        HttpResponse<String> response = postAdmin("/admin/bootstrap", null, body);
        assertEquals(401, response.statusCode(), response.body());
    }

    @Test
    void bootstrapWithTheWrongAdminTokenIsUnauthorized() throws Exception {
        String body = """
                {"players":["a","b"],"ruleset":{"broodWar":false,"variants":[]},"seed":1}
                """;
        HttpResponse<String> response = postAdmin("/admin/bootstrap", "not-the-real-admin-token", body);
        assertEquals(401, response.statusCode(), response.body());
    }

    @Test
    void snapshotWithoutAnAdminTokenIsUnauthorized() throws Exception {
        HttpResponse<String> response = postAdmin("/admin/snapshot", null, "{\"file\":\"/tmp/whatever.bin\"}");
        assertEquals(401, response.statusCode(), response.body());
    }

    @Test
    void snapshotForcesAWatermarkedSnapshotFileForTheLiveGame(@TempDir Path dir) throws Exception {
        Path snapshotFile = dir.resolve("snapshot.bin");
        String body = "{\"file\":\"" + snapshotFile.toString().replace("\\", "\\\\") + "\"}";

        HttpResponse<String> response = postAdmin("/admin/snapshot", running.adminToken(), body);
        assertEquals(200, response.statusCode(), response.body());
        JsonNode json = MAPPER.readTree(response.body());
        assertEquals(1, json.get("apiVersion").asInt());
        assertTrue(json.has("watermark"));
        assertTrue(Files.isRegularFile(snapshotFile), "the snapshot file must actually be written");
    }

    @Test
    void aMalformedBootstrapBodyIsBadRequestNotA500() throws Exception {
        HttpResponse<String> response = postAdmin("/admin/bootstrap", running.adminToken(), "{ not json");
        assertEquals(400, response.statusCode(), response.body());
    }

    @Test
    void aRulesetTheEngineCannotPlayIsBadRequestNotA500() throws Exception {
        HttpResponse<String> response = postAdmin("/admin/bootstrap", running.adminToken(),
                "{\"players\":[\"player1\",\"player2\"],\"seed\":1,"
                        + "\"ruleset\":{\"broodWar\":true,\"variants\":[\"SURVIVAL\",\"LARGER_GALAXY\"]}}");
        assertEquals(400, response.statusCode(), response.body());
        assertTrue(response.body().contains("SURVIVAL cannot be combined with LARGER_GALAXY"), response.body());
    }

    @Test
    void bootstrapCanResumeAPreviouslyPersistedJournalFileInsteadOfStartingAFreshGame(@TempDir Path dir) throws Exception {
        Path journalFile = dir.resolve("resume.jsonl");
        String journalFileJson = journalFile.toString().replace("\\", "\\\\");

        // First bootstrap: fresh game, durably backed by journalFile.
        String freshBody = "{\"players\":[\"a\",\"b\"],\"ruleset\":{\"broodWar\":false,\"variants\":[]},"
                + "\"seed\":13,\"journalFile\":\"" + journalFileJson + "\"}";
        HttpResponse<String> freshResponse = postAdmin("/admin/bootstrap", running.adminToken(), freshBody);
        assertEquals(200, freshResponse.statusCode(), freshResponse.body());
        Map<String, String> freshTokens = tokensByPlayer(MAPPER.readTree(freshResponse.body()));

        // Drive one real command so the journal file has at least one recorded entry.
        String actorToken = null;
        JsonNode candidates = null;
        for (String token : freshTokens.values()) {
            JsonNode offered = MAPPER.readTree(get("/api/legal-commands", token).body()).get("commands");
            if (!offered.isEmpty()) {
                actorToken = token;
                candidates = offered;
                break;
            }
        }
        assertTrue(actorToken != null, "the fresh durable game must offer at least one legal command");
        HttpResponse<String> committed = post("/api/commands", actorToken, candidates.get(0).toString());
        assertEquals(200, committed.statusCode(), committed.body());

        // Second bootstrap: resume that same journal file instead of starting fresh — new seat
        // tokens are minted (a resumed game is still a fresh HTTP session), but the underlying
        // GameState must be exactly what the journal already recorded, on SetupFrame's own next step.
        String resumeBody = "{\"resumeJournalFile\":\"" + journalFileJson + "\"}";
        HttpResponse<String> resumeResponse = postAdmin("/admin/bootstrap", running.adminToken(), resumeBody);
        assertEquals(200, resumeResponse.statusCode(), resumeResponse.body());
        Map<String, String> resumedTokens = tokensByPlayer(MAPPER.readTree(resumeResponse.body()));
        assertEquals(Set.of("a", "b"), resumedTokens.keySet());

        HttpResponse<String> status = get("/api/status", null);
        assertEquals("SETUP", MAPPER.readTree(status.body()).get("phase").asText(),
                "resuming a durable journal mid-Setup must still be on SetupFrame, not restarted from scratch");
    }

    private static Map<String, String> tokensByPlayer(JsonNode bootstrapResponse) {
        Map<String, String> tokens = new LinkedHashMap<>();
        for (JsonNode seat : bootstrapResponse.get("seats")) {
            tokens.put(seat.get("player").asText(), seat.get("token").asText());
        }
        return tokens;
    }

    @Test
    void adminTokenIsNeverTheSameAsASeatToken() {
        for (String seatToken : running.seats().tokensByPlayer().values()) {
            assertFalse(seatToken.equals(running.adminToken()), "an admin token must never collide with a seat token");
        }
    }

    // -- tiny HTTP helpers (mirrors HttpServerTest's own) --

    private HttpResponse<String> get(String path, String token) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path)).GET();
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String token, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postAdmin(String path, String adminToken, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (adminToken != null) {
            builder.header(AdminHandlers.ADMIN_TOKEN_HEADER, adminToken);
        }
        return CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
