package scboardgame.server.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import engine.state.PlayerId;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import scboardgame.server.ServerMain;
import scboardgame.server.codec.CatalogJson;

/**
 * S3's end-to-end proof (the phase doc's headline test): drive a whole game entirely over HTTP —
 * {@code java.net.http.HttpClient} against a real {@code ServerMain} bound to an ephemeral port,
 * never touching {@code GameHost}/the engine directly — from {@code newGame} through Setup and a
 * full no-combat round, plus the S3 exit checklist's authorization/malformed-body/refusal/read
 * cases.
 *
 * <p>Uses seed {@code 4242L}, the same one {@code GameHostWalkingSkeletonTest} (S1) pinned: it
 * completes a clean full round without an early Normal Victory firing at Regrouping.
 */
class HttpServerTest {

    private static final long SEED = 4242L;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    /** Mirrors {@code GameDriver}'s picking heuristic (S1 test support), operating on wire JSON instead of {@code Command}. */
    private static final Set<String> NON_PROGRESS_TYPES = Set.of(
            "DestroyUnit", "DestroyBase", "DestroyTransport",
            "TakeEventCardOption", "PlayEventCard",
            "MoveUnit", "TransportUnit", "LiftBase");

    private ServerMain.Running running;
    private String baseUrl;
    private Map<PlayerId, String> tokens;

    @BeforeEach
    void startServer() {
        running = ServerMain.start(0, SEED);
        baseUrl = "http://localhost:" + running.port();
        tokens = running.seats().tokensByPlayer();
    }

    @AfterEach
    void stopServer() {
        running.stop();
    }

    @Test
    void twoSeatClientDrivesAFullGameFromNewGameThroughSetupAndANoCombatRoundOverHttp() throws Exception {
        assertEquals("SETUP", parse(get("/api/status", null)).get("phase").asText());

        int submitted = driveOneFullRound();

        assertTrue(submitted > 0, "the HTTP drive should have submitted at least one command");
        String finalPhase = parse(get("/api/status", null)).get("phase").asText();
        assertTrue(finalPhase.equals("PLANNING") || finalPhase.equals("GAME_OVER"),
                "expected a fresh Planning frame (or a legitimate early game-over — S1 note) but was " + finalPhase);
    }

    @Test
    void aWellFormedCommandActingAsAnotherPlayerIsForbidden() throws Exception {
        Map.Entry<PlayerId, String> actor = findActorWithLegalCommands();
        JsonNode candidates = parse(get("/api/legal-commands", actor.getValue())).get("commands");
        JsonNode command = candidates.get(0);

        String otherToken = tokens.entrySet().stream()
                .filter(e -> !e.getKey().equals(actor.getKey()))
                .findFirst()
                .orElseThrow()
                .getValue();

        HttpResponse<String> response = post("/api/commands", otherToken, command.toString());
        assertEquals(403, response.statusCode(), response.body());
    }

    @Test
    void missingBearerTokenIsUnauthorized() throws Exception {
        HttpResponse<String> response = post("/api/commands", null, "{}");
        assertEquals(401, response.statusCode(), response.body());
    }

    @Test
    void unknownBearerTokenIsUnauthorized() throws Exception {
        HttpResponse<String> response = post("/api/commands", "not-a-real-token", "{}");
        assertEquals(401, response.statusCode(), response.body());
    }

    @Test
    void legalCommandsAlsoRequiresAValidToken() throws Exception {
        assertEquals(401, get("/api/legal-commands", null).statusCode());
        assertEquals(401, get("/api/legal-commands", "garbage").statusCode());
    }

    @Test
    void malformedJsonBodyIsBadRequestNotA500() throws Exception {
        String anyToken = tokens.values().iterator().next();
        HttpResponse<String> response = post("/api/commands", anyToken, "{ this is not json");
        assertEquals(400, response.statusCode(), response.body());
    }

    @Test
    void aWellFormedButIllegalCommandIsRefusedWithARuleId() throws Exception {
        // At a brand-new game (SetupFrame), a Regrouping-only command is well-formed but illegal
        // for any player — DeclineEventCards needs only its own `player` field to encode.
        Map.Entry<PlayerId, String> seat = tokens.entrySet().iterator().next();
        String body = "{\"@type\":\"DeclineEventCards\",\"player\":\"" + seat.getKey().leader() + "\"}";

        HttpResponse<String> response = post("/api/commands", seat.getValue(), body);

        assertEquals(422, response.statusCode(), response.body());
        JsonNode json = MAPPER.readTree(response.body());
        assertEquals(1, json.get("apiVersion").asInt());
        assertTrue(json.has("rejection"), "expected a rejection envelope: " + json);
        assertTrue(json.get("rejection").has("rule"), "the rejection must carry its governing RuleId: " + json);
    }

    @Test
    void statusRespondsWithWellFormedJsonAndNoTokenRequired() throws Exception {
        JsonNode status = parse(get("/api/status", null));
        assertEquals(1, status.get("apiVersion").asInt());
        assertTrue(status.has("round"));
        assertTrue(status.has("phase"));
        assertTrue(status.has("currentPlayer"));
    }

    @Test
    void catalogCarriesTheSchemaVersion() throws Exception {
        JsonNode catalog = parse(get("/api/catalog", null));
        assertEquals(CatalogJson.SCHEMA_VERSION, catalog.get("schemaVersion").asInt());
    }

    @Test
    void metaListsPlayersAndNeverLeaksASeatToken() throws Exception {
        HttpResponse<String> response = get("/api/meta", null);
        assertEquals(200, response.statusCode());
        JsonNode meta = parse(response);
        assertEquals(1, meta.get("apiVersion").asInt());
        assertTrue(meta.has("gameId"));
        assertTrue(meta.has("ruleset"));
        assertEquals(tokens.size(), meta.get("players").size());

        for (String token : tokens.values()) {
            assertFalse(response.body().contains(token), "GET /api/meta must never expose a seat token");
        }
    }

    @Test
    void healthIsATrivial200() throws Exception {
        assertEquals(200, get("/api/health", null).statusCode());
    }

    // -- driving the game entirely over HTTP, mirroring GameDriver's (S1) picking heuristic --

    private int driveOneFullRound() throws Exception {
        boolean sawExecution = false;
        boolean sawRegrouping = false;
        int submitted = 0;
        int guard = 20_000;

        while (guard-- > 0) {
            String phase = parse(get("/api/status", null)).get("phase").asText();
            if (phase.equals("PLANNING") && sawExecution && sawRegrouping) {
                return submitted;
            }
            if (phase.equals("EXECUTION")) {
                sawExecution = true;
            }
            if (phase.equals("REGROUPING")) {
                sawRegrouping = true;
            }
            if (phase.equals("GAME_OVER")) {
                // A genuine early Normal Victory is a correctly-reached terminal state (S1 note);
                // acceptable here too since this test's real target is wire-drivability.
                return submitted;
            }

            Map.Entry<PlayerId, String> actor = findActorWithLegalCommands();
            JsonNode candidates = parse(get("/api/legal-commands", actor.getValue())).get("commands");
            JsonNode chosen = pick(candidates);

            HttpResponse<String> response = post("/api/commands", actor.getValue(), chosen.toString());
            assertEquals(200, response.statusCode(),
                    "a command drawn from legal-commands was refused over HTTP: " + chosen + " -> " + response.body());
            submitted++;
        }
        fail("didn't reach a fresh Planning frame within the iteration guard");
        return submitted;
    }

    private Map.Entry<PlayerId, String> findActorWithLegalCommands() throws Exception {
        for (Map.Entry<PlayerId, String> entry : tokens.entrySet()) {
            JsonNode candidates = parse(get("/api/legal-commands", entry.getValue())).get("commands");
            if (!candidates.isEmpty()) {
                return entry;
            }
        }
        fail("stuck: no seat has any legal command");
        throw new AssertionError("unreachable");
    }

    private static final List<String> PREFERRED_TYPES = List.of(
            "PassBuildStep", "PassMobilizeStep", "ExecuteOrder", "DeclineEventCards", "DeclineBasePlacement");

    private static JsonNode pick(JsonNode candidates) {
        for (String preferred : PREFERRED_TYPES) {
            for (JsonNode candidate : candidates) {
                if (candidate.get("@type").asText().equals(preferred)) {
                    return candidate;
                }
            }
        }
        for (JsonNode candidate : candidates) {
            if (!NON_PROGRESS_TYPES.contains(candidate.get("@type").asText())) {
                return candidate;
            }
        }
        return candidates.get(0);
    }

    // -- tiny HTTP helpers --

    private static JsonNode parse(HttpResponse<String> response) throws Exception {
        assertEquals(200, response.statusCode(), "expected 200, got: " + response.body());
        return MAPPER.readTree(response.body());
    }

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
}
