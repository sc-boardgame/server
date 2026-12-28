package scboardgame.server.bugreport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import scboardgame.server.ServerMain;
import scboardgame.server.bootstrap.GameConfig;
import scboardgame.server.persistence.PersistenceConfig;

/**
 * The test this feature exists to keep honest: <b>the GitHub personal access token never leaves the
 * server.</b> Not in a response body, not in the issue that gets filed, not in a log line, not in
 * an error message.
 *
 * <p>Every case here drives the full HTTP path against a {@link FakeGitHub} configured to be as
 * unhelpful as a real upstream could plausibly be — it <em>echoes the {@code Authorization} header
 * back in its error body</em>, which is the exact shape that turns a well-meaning "include the
 * upstream response so we can debug it" into a leaked credential. That case cannot be provoked
 * against the real api.github.com, which is precisely why the seam exists.
 *
 * <p>Log output is captured by swapping {@code System.out}/{@code System.err}, which is where this
 * build's SLF4J provider writes. Each assertion also checks that the <em>redaction marker</em> is
 * present where the token would have been: a test that only asserted absence would pass just as
 * well against a server that logged nothing at all, which proves nothing.
 */
class TokenNeverLeaksTest {

    /** Shaped like a real GitHub PAT so a partial/prefix leak would be caught too. */
    private static final String TOKEN = "ghp_S3cr3tTokenThatMustNeverAppearAnywhere0001";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    private FakeGitHub gitHub;
    private ServerMain.Running running;
    private String baseUrl;
    private PrintStream realOut;
    private PrintStream realErr;
    private ByteArrayOutputStream capturedOut;
    private ByteArrayOutputStream capturedErr;

    @BeforeEach
    void startAndCaptureLogs() throws IOException {
        gitHub = FakeGitHub.start();
        Map<String, String> env = new HashMap<>();
        env.put(BugReportConfig.REPO, "acme/widgets");
        env.put(BugReportConfig.TOKEN, TOKEN);
        env.put(BugReportConfig.API_BASE_URL, gitHub.baseUrl());
        running = ServerMain.start(0, 4242L, 4096,
                PersistenceConfig.fromMap(Map.of()), GameConfig.fromMap(Map.of()),
                BugReportConfig.fromMap(env));
        baseUrl = "http://localhost:" + running.port();

        realOut = System.out;
        realErr = System.err;
        capturedOut = new ByteArrayOutputStream();
        capturedErr = new ByteArrayOutputStream();
        System.setOut(new PrintStream(capturedOut, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(capturedErr, true, StandardCharsets.UTF_8));
    }

    @AfterEach
    void restoreLogsAndStop() {
        System.setOut(realOut);
        System.setErr(realErr);
        running.stop();
        gitHub.close();
    }

    /**
     * The hostile case. GitHub answers 401 and quotes the {@code Authorization} header it was sent;
     * the server must diagnose the failure to the client and to its own log without carrying the
     * credential through either.
     */
    @Test
    void anUpstreamErrorThatEchoesTheAuthorizationHeaderLeaksNothing() throws Exception {
        gitHub.respondWith(401, "unused — the stub echoes the header instead");
        gitHub.echoAuthorizationInResponse();

        HttpResponse<String> response = post("{\"text\":\"everything is broken\"}");

        assertEquals(502, response.statusCode(), response.body());
        String error = MAPPER.readTree(response.body()).get("error").asText();
        assertTrue(error.contains("<redacted>"),
                "the upstream echoed the header, so the response must show it was scrubbed — "
                        + "otherwise this test would pass against a server that simply said nothing: "
                        + error);
        assertNoTokenAnywhere(response.body());
    }

    /**
     * A user who pastes their own copy of the token into the report must not have it published into
     * an issue by this server. {@code IssueAssembler} never sees the token, so this is caught on the
     * way out instead — the one place that does know it.
     */
    @Test
    void aTokenPastedIntoTheFreetextIsNotRepublishedIntoTheIssue() throws Exception {
        HttpResponse<String> response = post(MAPPER.createObjectNode()
                .put("text", "I set SC_BUGREPORT_GITHUB_TOKEN=" + TOKEN + " and it still fails")
                .toString());

        assertEquals(201, response.statusCode(), response.body());
        String issueBody = MAPPER.readTree(gitHub.onlyRequest().body()).get("body").asText();
        assertFalse(issueBody.contains(TOKEN),
                "the issue body is published to a tracker; the credential must not ride along");
        assertTrue(issueBody.contains("<redacted>"), "and the reader must be told why the text changed");
        assertNoTokenAnywhere(response.body());
    }

    /**
     * The client-supplied context and event log are echoed into the issue too, and are exactly the
     * fields a compromised or careless client might stuff a captured header into.
     */
    @Test
    void aTokenSmuggledThroughTheClientContextOrEventLogIsAlsoScrubbed() throws Exception {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("text", "context leak");
        payload.set("client", MAPPER.createObjectNode().put("authHeader", "Bearer " + TOKEN));
        payload.putArray("eventLog").add("sent Authorization: Bearer " + TOKEN);

        HttpResponse<String> response = post(payload.toString());

        assertEquals(201, response.statusCode(), response.body());
        assertFalse(gitHub.onlyRequest().body().contains(TOKEN),
                "neither the client context nor the client log may carry the credential into the issue");
        assertNoTokenAnywhere(response.body());
    }

    @Test
    void theConfigEndpointExposesNoCredentialAtAll() throws Exception {
        HttpResponse<String> response = CLIENT.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/bug-report/config")).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
        assertNoTokenAnywhere(response.body());
    }

    /**
     * The successful path logs too — one INFO line per filed report. Proves that line carries the
     * issue number and not the credential it was filed with.
     */
    @Test
    void theSuccessLogLineNamesTheIssueAndNotTheCredential() throws Exception {
        HttpResponse<String> response = post("{\"text\":\"a perfectly ordinary report\"}");

        assertEquals(201, response.statusCode(), response.body());
        assertTrue(logs().contains("bug report filed as issue #42"),
                "the success path must actually log something, or 'the log has no token in it' is "
                        + "a vacuous claim: " + logs());
        assertNoTokenAnywhere(response.body());
    }

    /** Asserts the token is absent from the response body and from everything written to the log. */
    private void assertNoTokenAnywhere(String responseBody) {
        assertFalse(responseBody.contains(TOKEN),
                "the token appeared in a response body: " + responseBody);
        String logs = logs();
        assertFalse(logs.contains(TOKEN), "the token appeared in the log output: " + logs);
        // The stub only ever receives the token in the one place it belongs.
        for (FakeGitHub.Received sent : gitHub.received()) {
            assertEquals("Bearer " + TOKEN, sent.authorization());
            assertFalse(sent.body().contains(TOKEN),
                    "the token reached GitHub in the request body, not just the header: " + sent.body());
        }
    }

    private String logs() {
        return capturedOut.toString(StandardCharsets.UTF_8) + capturedErr.toString(StandardCharsets.UTF_8);
    }

    private HttpResponse<String> post(String body) throws Exception {
        return CLIENT.send(HttpRequest.newBuilder(URI.create(baseUrl + "/api/bug-report"))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + running.seats().tokensByPlayer().values().iterator().next())
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
