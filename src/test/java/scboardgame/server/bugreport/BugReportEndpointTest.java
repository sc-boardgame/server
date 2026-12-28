package scboardgame.server.bugreport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import engine.command.Command;
import engine.event.Event;
import engine.state.GameState;
import engine.state.PlayerId;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import scboardgame.server.ServerMain;
import scboardgame.server.bootstrap.GameConfig;
import scboardgame.server.codec.OutboundJson;
import scboardgame.server.host.GameHost;
import scboardgame.server.host.Journal;
import scboardgame.server.persistence.PersistenceConfig;

/**
 * {@code GET /api/bug-report/config} and {@code POST /api/bug-report}, driven over real HTTP
 * against a real {@code ServerMain} — and, on the far side, against {@link FakeGitHub} rather than
 * {@code api.github.com}. Nothing in this suite can create an issue in anybody's repository: the
 * only thing that decides where the request goes is {@code SC_BUGREPORT_GITHUB_API_BASE_URL}, and
 * every test here points it at a loopback stub.
 *
 * <p>Covers the whole documented contract: 201, 400 (empty text / malformed / oversized), 401, 429, 502
 * and 503.
 */
class BugReportEndpointTest {

    private static final long SEED = 4242L;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient CLIENT = HttpClient.newHttpClient();
    private static final String TOKEN = "ghp_endpointTestTokenNotReal";

    private FakeGitHub gitHub;
    private ServerMain.Running running;
    private String baseUrl;

    @BeforeEach
    void startServerAndStub() throws IOException {
        gitHub = FakeGitHub.start();
        running = start(enabledConfig(gitHub.baseUrl()));
        baseUrl = "http://localhost:" + running.port();
    }

    @AfterEach
    void stopServerAndStub() {
        running.stop();
        gitHub.close();
    }

    // -- config --------------------------------------------------------------------------------

    @Test
    void configReportsEnabledAndTheClientsSizeBudgetButNeverAnythingSecret() throws Exception {
        HttpResponse<String> response = get("/api/bug-report/config");

        assertEquals(200, response.statusCode(), response.body());
        JsonNode body = MAPPER.readTree(response.body());
        assertTrue(body.get("enabled").asBoolean());
        assertEquals(BugReportRequest.MAX_TEXT_CHARS, body.get("maxTextChars").asInt());
        assertEquals(BugReportRequest.MAX_REQUEST_BYTES, body.get("maxRequestBytes").asInt());
        assertFalse(response.body().contains(TOKEN), "the config endpoint must expose no credential");
        assertFalse(response.body().contains("acme"),
                "nor where reports go — a client that knows the repository knows the account: "
                        + response.body());
    }

    @Test
    void configReportsDisabledWhenTheEnvironmentNamesNoRepository() throws Exception {
        ServerMain.Running unconfigured = start(BugReportConfig.disabled());
        try {
            HttpResponse<String> response = CLIENT.send(
                    HttpRequest.newBuilder(URI.create("http://localhost:" + unconfigured.port()
                            + "/api/bug-report/config")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());

            assertEquals(200, response.statusCode());
            assertFalse(MAPPER.readTree(response.body()).get("enabled").asBoolean(),
                    "unset means off, and a client must be able to hide the tab: " + response.body());
        } finally {
            unconfigured.stop();
        }
    }

    // -- the happy path ------------------------------------------------------------------------

    @Test
    void aReportIsFiledAsAnIssueAndTheCallerGetsItsUrlAndNumber() throws Exception {
        HttpResponse<String> response = post("/api/bug-report",
                "{\"text\":\"The board goes blank after Execute.\"}");

        assertEquals(201, response.statusCode(), response.body());
        JsonNode body = MAPPER.readTree(response.body());
        assertEquals("https://github.com/acme/widgets/issues/42", body.get("url").asText());
        assertEquals(42, body.get("number").asInt());

        FakeGitHub.Received sent = gitHub.onlyRequest();
        assertEquals("/repos/acme/widgets/issues", sent.path());
        assertEquals("Bearer " + TOKEN, sent.authorization(),
                "the token belongs in exactly one place: the outbound Authorization header");
        JsonNode issue = MAPPER.readTree(sent.body());
        assertTrue(issue.get("title").asText().startsWith("[bug report] "), issue.get("title").asText());
        assertTrue(issue.get("body").asText().contains("The board goes blank after Execute."));
    }

    /**
     * The point of the whole feature: the issue carries the <em>server's</em> journal, not the
     * client's account of it. This plays a real command first so there is something to carry.
     */
    @Test
    void theIssueCarriesTheServersOwnJournalAndStateNotJustWhatTheClientSent() throws Exception {
        playOneCommand();

        HttpResponse<String> response = post("/api/bug-report",
                "{\"text\":\"desync\",\"client\":{\"appVersion\":\"1.2.3\"},"
                        + "\"eventLog\":[\"client saw an order placed\"]}");

        assertEquals(201, response.statusCode(), response.body());
        String issueBody = MAPPER.readTree(gitHub.onlyRequest().body()).get("body").asText();

        assertTrue(issueBody.contains(running.gameId()), "the game id");
        assertTrue(issueBody.contains("Server event log — FULL and UNREDACTED"), "the server's section");
        assertTrue(issueBody.contains("    [1] "), "the journal's first entry, from the server's own log");
        assertTrue(issueBody.contains("RNG seed"), "the seed, without which the journal cannot be replayed");
        assertTrue(issueBody.contains("catalog schemaVersion"), "build/version context");
        assertTrue(issueBody.contains("engine build"), "build/version context");
        assertTrue(issueBody.contains("Client event log"), "the client's view, labelled as the client's");
        assertTrue(issueBody.contains("client saw an order placed"), "and actually included");
        assertTrue(issueBody.contains("1.2.3"), "the client's free-form context, reproduced");
    }

    /**
     * The property the whole feature turns on: the issue carries the server's <b>full unredacted</b>
     * state and raw journal, not the reporting seat's redacted slice of them.
     *
     * <p>It is pinned against a discriminator that cannot drift into a false pass. Every seat's
     * {@code PlayerView} zeroes the {@code Rng} — this test asserts that first, as a precondition —
     * so the real {@code Rng} appearing in the issue is proof that the state did not come through
     * {@code Engine.viewFor}. Alongside it: the other player's own record, and every raw {@code
     * Event} from the journal verbatim. Setup deals both players their planets, so those events
     * genuinely carry a seat's private information.
     */
    @Test
    void theIssueCarriesTheFullUnredactedStateAndNotTheReportersRedactedView() throws Exception {
        playUntilBothPlayersExist();

        PlayerId reporter = running.players().get(0);
        PlayerId other = running.players().get(1);
        GameState state = running.host().currentState();
        String redactedView = OutboundJson.encode(running.host().viewFor(reporter)).toString();
        String rng = OutboundJson.encode(state.rng()).toString();

        assertFalse(redactedView.contains(rng),
                "precondition: a seat's own view must blank the Rng, or this test proves nothing");

        HttpResponse<String> response = postWithAuth(
                "{\"text\":\"my opponent's move did something impossible\"}",
                running.seats().tokensByPlayer().get(reporter));

        assertEquals(201, response.statusCode(), response.body());
        String issueBody = MAPPER.readTree(gitHub.onlyRequest().body()).get("body").asText();

        assertTrue(issueBody.contains(rng),
                "the issue must carry the real Rng — the one thing no seat's view ever shows: " + rng);
        assertTrue(issueBody.contains(OutboundJson.encode(state.players().get(other)).toString()),
                "and the other player's own record, not just the reporter's");
        for (Journal.Entry entry : running.host().journal().entriesFrom(0)) {
            for (Event event : entry.events()) {
                String encoded = OutboundJson.encode(event).toString();
                assertTrue(issueBody.contains(encoded),
                        "every raw Event must appear verbatim, not as a RedactedEvent: " + encoded);
            }
        }
        assertTrue(issueBody.startsWith("> **This issue contains the server's FULL, UNREDACTED game state.**"),
                "and the reader must be warned before they read any of it");
    }

    @Test
    void whileTheGameIsOnAPublicIssueHoldsNothingThatAPlayerCouldNotKnow() throws Exception {
        gitHub.makePublic();
        playUntilBothPlayersExist();
        GameState state = running.host().currentState();

        HttpResponse<String> response = post("/api/bug-report",
                "{\"text\":\"the map froze\",\"eventLog\":[\"you drew Stim Packs\"]}");

        assertEquals(201, response.statusCode(), response.body());
        String issueBody = MAPPER.readTree(gitHub.onlyRequest().body()).get("body").asText();
        assertTrue(issueBody.contains("the map froze"));
        assertTrue(issueBody.contains(running.gameId()), "where to look the rest up");
        assertFalse(issueBody.contains(OutboundJson.encode(state.rng()).toString()), "the Rng");
        assertFalse(issueBody.contains(String.valueOf(SEED)), "the seed");
        assertFalse(issueBody.contains("you drew Stim Packs"), "the reporter's own cards");
        for (Journal.Entry entry : running.host().journal().entriesFrom(0)) {
            for (Event event : entry.events()) {
                assertFalse(issueBody.contains(OutboundJson.encode(event).toString()), "a raw event");
            }
        }
    }

    @Test
    void onlyASeatOfThisGameMayReport() throws Exception {
        String token = running.seats().tokensByPlayer().get(running.players().get(1));

        assertEquals(201, postWithAuth("{\"text\":\"attributed\"}", token).statusCode());
        assertTrue(MAPPER.readTree(gitHub.onlyRequest().body()).get("body").asText()
                .contains("seat `" + running.players().get(1).leader() + "`"));

        assertEquals(401, postWithAuth("{\"text\":\"who am I\"}", "not-a-real-token").statusCode());
        assertEquals(1, gitHub.received().size());
    }

    // -- 400 -----------------------------------------------------------------------------------

    @Test
    void anEmptyOrMissingTextIsRejectedAndNothingIsFiled() throws Exception {
        assertEquals(400, post("/api/bug-report", "{\"text\":\"\"}").statusCode());
        assertEquals(400, post("/api/bug-report", "{\"text\":\"   \\n  \"}").statusCode());
        assertEquals(400, post("/api/bug-report", "{}").statusCode());
        assertEquals(400, post("/api/bug-report", "{\"text\":42}").statusCode());

        assertTrue(gitHub.received().isEmpty(), "a rejected report must never reach GitHub");
    }

    @Test
    void aMalformedBodyIsBadRequestNotA500() throws Exception {
        HttpResponse<String> response = post("/api/bug-report", "{ this is not json");

        assertEquals(400, response.statusCode(), response.body());
        assertTrue(MAPPER.readTree(response.body()).has("error"));
        assertTrue(gitHub.received().isEmpty());
    }

    @Test
    void aWronglyTypedEventLogIsBadRequest() throws Exception {
        assertEquals(400, post("/api/bug-report", "{\"text\":\"hi\",\"eventLog\":\"one string\"}").statusCode());
        assertEquals(400, post("/api/bug-report", "{\"text\":\"hi\",\"eventLog\":[1,2,3]}").statusCode());
    }

    /** Over the freetext cap is a 400 with the number in it, never a silent shortening. */
    @Test
    void anOverlongFreetextIsRejectedRatherThanTruncated() throws Exception {
        String tooLong = "x".repeat(BugReportRequest.MAX_TEXT_CHARS + 1);

        HttpResponse<String> response = post("/api/bug-report",
                MAPPER.createObjectNode().put("text", tooLong).toString());

        assertEquals(400, response.statusCode(), response.body());
        String error = MAPPER.readTree(response.body()).get("error").asText();
        assertTrue(error.contains(String.valueOf(BugReportRequest.MAX_TEXT_CHARS)),
                "the limit has to be in the message, or a UI cannot tell the user what to do: " + error);
        assertTrue(gitHub.received().isEmpty());
    }

    @Test
    void anOversizedBodyIsRejectedOnItsDeclaredLengthAndNeverBuffered() throws Exception {
        StringBuilder body = new StringBuilder("{\"text\":\"hi\",\"eventLog\":[");
        String line = "\"" + "z".repeat(200) + "\",";
        while (body.length() < BugReportRequest.MAX_REQUEST_BYTES + 1_000) {
            body.append(line);
        }
        body.append("\"end\"]}");

        HttpResponse<String> response = post("/api/bug-report", body.toString());

        assertEquals(400, response.statusCode(), response.body());
        String error = MAPPER.readTree(response.body()).get("error").asText();
        assertTrue(error.contains(String.valueOf(BugReportRequest.MAX_REQUEST_BYTES)), error);
        assertTrue(gitHub.received().isEmpty());
    }

    // -- 503 -----------------------------------------------------------------------------------

    @Test
    void postingToAnUnconfiguredServerIsServiceUnavailableNotAnError() throws Exception {
        ServerMain.Running unconfigured = start(BugReportConfig.disabled());
        try {
            HttpResponse<String> response = CLIENT.send(
                    HttpRequest.newBuilder(URI.create(
                                    "http://localhost:" + unconfigured.port() + "/api/bug-report"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"text\":\"hello\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());

            assertEquals(503, response.statusCode(), response.body());
            assertEquals(BugReportHandler.DISABLED_MESSAGE,
                    MAPPER.readTree(response.body()).get("error").asText());
        } finally {
            unconfigured.stop();
        }
    }

    // -- 502 -----------------------------------------------------------------------------------

    @Test
    void aGitHubRejectionBecomesA502ThatNamesTheStatusWithoutLeakingHeaders() throws Exception {
        gitHub.respondWith(403, "{\"message\":\"Issues are disabled for this repo\"}");

        HttpResponse<String> response = post("/api/bug-report", "{\"text\":\"please file this\"}");

        assertEquals(502, response.statusCode(), response.body());
        String error = MAPPER.readTree(response.body()).get("error").asText();
        assertTrue(error.contains("403"), "the upstream status is the diagnosis: " + error);
        assertTrue(error.contains("Issues are disabled"), "as is GitHub's own message: " + error);
        assertFalse(error.contains(TOKEN));
    }

    @Test
    void aSuccessfulStatusWithNoIssueNumberIsAlsoA502RatherThanAFabricatedUrl() throws Exception {
        gitHub.respondWith(201, "{\"ok\":true}");

        HttpResponse<String> response = post("/api/bug-report", "{\"text\":\"hi\"}");

        assertEquals(502, response.statusCode(), response.body());
    }

    @Test
    void anUnreachableGitHubBecomesA502NotAHangOrA500() throws Exception {
        int deadPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            deadPort = socket.getLocalPort();
        }
        ServerMain.Running offline = start(enabledConfig("http://127.0.0.1:" + deadPort));
        try {
            HttpResponse<String> response = CLIENT.send(
                    HttpRequest.newBuilder(URI.create("http://localhost:" + offline.port() + "/api/bug-report"))
                            .header("Content-Type", "application/json")
                            .header("Authorization", "Bearer " + tokenOfFirstSeat(offline))
                            .POST(HttpRequest.BodyPublishers.ofString("{\"text\":\"unreachable\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());

            assertEquals(502, response.statusCode(), response.body());
            String error = MAPPER.readTree(response.body()).get("error").asText();
            assertTrue(error.contains("could not reach GitHub"), error);
            assertFalse(error.contains(TOKEN));
        } finally {
            offline.stop();
        }
    }

    // -- 429 -----------------------------------------------------------------------------------

    /**
     * An endpoint that writes to somebody else's issue tracker needs a ceiling.
     * {@link RateLimit} has its own unit test for the arithmetic; this one only proves the handler
     * is actually behind it and answers with a status a client can back off on.
     */
    @Test
    void aClientPastTheRateLimitIsToldToSlowDownAndStopsReachingGitHub() throws Exception {
        for (int i = 0; i < RateLimit.PER_CLIENT_LIMIT; i++) {
            assertEquals(201, post("/api/bug-report", "{\"text\":\"report " + i + "\"}").statusCode());
        }

        HttpResponse<String> refused = post("/api/bug-report", "{\"text\":\"one too many\"}");

        assertEquals(429, refused.statusCode(), refused.body());
        assertTrue(refused.headers().firstValue("Retry-After").isPresent(),
                "a client that is told to slow down needs to be told for how long");
        assertEquals(RateLimit.PER_CLIENT_LIMIT, gitHub.received().size(),
                "the refused report must never have reached GitHub");
    }

    // -- helpers -------------------------------------------------------------------------------

    private static ServerMain.Running start(BugReportConfig bugReport) {
        return ServerMain.start(0, SEED, 4096,
                PersistenceConfig.fromMap(Map.of()), GameConfig.fromMap(Map.of()), bugReport);
    }

    private static BugReportConfig enabledConfig(String apiBaseUrl) {
        Map<String, String> env = new HashMap<>();
        env.put(BugReportConfig.REPO, "https://github.com/acme/widgets");
        env.put(BugReportConfig.TOKEN, TOKEN);
        env.put(BugReportConfig.API_BASE_URL, apiBaseUrl);
        return BugReportConfig.fromMap(env);
    }

    /** Commits one real command so the journal — the thing the report is supposed to carry — is not empty. */
    private void playOneCommand() {
        for (PlayerId seat : running.players()) {
            List<Command> legal = running.host().legalCommands(seat);
            if (!legal.isEmpty()) {
                GameHost.SubmitResult result = running.host().submit(seat, legal.get(0));
                assertTrue(result instanceof GameHost.Accepted,
                        "a command drawn from legalCommands should commit: " + result);
                return;
            }
        }
        throw new AssertionError("no seat had a legal command to play");
    }

    /**
     * Drives Setup far enough that both seats have a {@code Player} record and their planets have
     * been dealt — i.e. that there is genuinely private, per-seat information for the unredacted
     * assertions above to find.
     */
    private void playUntilBothPlayersExist() {
        for (int guard = 0; guard < 200; guard++) {
            if (running.host().currentState().players().size() >= 2) {
                return;
            }
            playOneCommand();
        }
        throw new AssertionError("Setup never minted both players");
    }

    private static String tokenOfFirstSeat(ServerMain.Running server) {
        return server.seats().tokensByPlayer().get(server.players().getFirst());
    }

    private HttpResponse<String> get(String path) throws Exception {
        return CLIENT.send(HttpRequest.newBuilder(URI.create(baseUrl + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        return CLIENT.send(HttpRequest.newBuilder(URI.create(baseUrl + path))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + tokenOfFirstSeat(running))
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postWithAuth(String body, String token) throws Exception {
        return CLIENT.send(HttpRequest.newBuilder(URI.create(baseUrl + "/api/bug-report"))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + token)
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
