package scboardgame.server.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import scboardgame.server.ServerMain;
import scboardgame.server.bootstrap.AdminHandlers;
import scboardgame.server.bootstrap.GameConfig;
import scboardgame.server.persistence.PersistenceConfig;

/**
 * CORS ({@code manager/docs/implementation/contracts.md} §2.3), driven over real HTTP.
 *
 * <p>The topology that makes this necessary: one shared {@code ui-browser} deployment and one API
 * Route per game, so gameplay is cross-origin by design rather than as an escape hatch. Every
 * assertion here is something that, if wrong, produces a game which provisions cleanly and then
 * fails in the browser — the failure mode the manager's plan calls out by name.
 *
 * <p>Two of these carry more weight than the rest:
 * <ul>
 *   <li><b>{@code /admin/*} must carry no CORS headers.</b> The admin token provisions games and
 *       mints seats; making it usable from a web page would hand the whole deployment to anyone who
 *       can get a browser to send that header.
 *   <li><b>{@code /api/events} must be covered.</b> It is the endpoint most likely to be missed,
 *       and when it is, nothing errors — the event stream simply never starts.
 * </ul>
 */
class CorsTest {

    private static final HttpClient CLIENT = HttpClient.newHttpClient();
    private static final PersistenceConfig MEMORY = PersistenceConfig.fromMap(Map.of());
    private static final String ALLOWED = "https://play.apps.example.com";
    private static final String ALSO_ALLOWED = "https://manager.apps.example.com";
    private static final String FOREIGN = "https://evil.example.com";

    private ServerMain.Running running;

    @AfterEach
    void stopServer() {
        if (running != null) {
            running.stop();
        }
    }

    private void startWithOrigins(String origins) {
        Map<String, String> env = origins == null
                ? Map.of()
                : Map.of(GameConfig.CORS_ALLOWED_ORIGINS, origins);
        running = ServerMain.start(0, 4242L, 256, MEMORY, GameConfig.fromMap(env));
    }

    // --- the allow-list ---------------------------------------------------------------------------

    @Test
    void aPreflightFromAnAllowedOriginIsAnswered() throws Exception {
        startWithOrigins(ALLOWED);

        HttpResponse<String> response = preflight("/api/commands", ALLOWED, "POST", "authorization,content-type");

        assertTrue(response.statusCode() < 400,
                "an unanswered preflight is how 'the app just cannot talk to the server' looks: "
                        + response.statusCode());
        assertEquals(Optional.of(ALLOWED), header(response, "Access-Control-Allow-Origin"));
    }

    @Test
    void theOriginIsEchoedNeverWildcarded() throws Exception {
        startWithOrigins(ALLOWED + "," + ALSO_ALLOWED);

        for (String origin : new String[] {ALLOWED, ALSO_ALLOWED}) {
            HttpResponse<String> response = preflight("/api/commands", origin, "POST", "authorization");
            assertEquals(Optional.of(origin), header(response, "Access-Control-Allow-Origin"),
                    "each allowed origin must be echoed back verbatim");
            assertNotEquals(Optional.of("*"), header(response, "Access-Control-Allow-Origin"),
                    "a wildcard would let any page drive a seat whose token leaked — the API is "
                            + "credentialed by an Authorization header");
        }
    }

    @Test
    void anOriginOutsideTheAllowListGetsNoAllowHeader() throws Exception {
        startWithOrigins(ALLOWED);

        HttpResponse<String> response = preflight("/api/commands", FOREIGN, "POST", "authorization");

        assertTrue(header(response, "Access-Control-Allow-Origin").isEmpty(),
                "an unlisted origin must not be granted access");
    }

    @Test
    void aSimpleGetFromAnAllowedOriginCarriesTheAllowHeader() throws Exception {
        startWithOrigins(ALLOWED);

        HttpResponse<String> response = CLIENT.send(
                HttpRequest.newBuilder(uri("/api/status")).header("Origin", ALLOWED).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode(), response.body());
        assertEquals(Optional.of(ALLOWED), header(response, "Access-Control-Allow-Origin"),
                "the preflight is not enough — the actual response needs the header too");
    }

    // --- the SSE feed -----------------------------------------------------------------------------

    @Test
    void theEventStreamIsInsideTheCorsScope() throws Exception {
        startWithOrigins(ALLOWED);

        // Preflighted rather than opened: an Authorization header makes the browser preflight
        // /api/events before the EventSource/fetch ever starts, so this is the request that
        // actually decides whether the stream can begin.
        HttpResponse<String> response = preflight("/api/events", ALLOWED, "GET", "authorization,last-event-id");

        assertEquals(Optional.of(ALLOWED), header(response, "Access-Control-Allow-Origin"),
                "if /api/events is outside the CORS scope the stream silently never starts");
    }

    @Test
    void lastEventIdIsExposedSoResumeWorksCrossOrigin() throws Exception {
        startWithOrigins(ALLOWED);

        HttpResponse<String> response = CLIENT.send(
                HttpRequest.newBuilder(uri("/api/status")).header("Origin", ALLOWED).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        String exposed = header(response, "Access-Control-Expose-Headers").orElse("");
        assertTrue(exposed.toLowerCase().contains("last-event-id"),
                "a cross-origin reader cannot see a non-simple response header unless it is "
                        + "exposed, and Last-Event-ID is what the resume path reads: " + exposed);
    }

    // --- /admin is not a browser surface -------------------------------------------------------------

    @Test
    void adminEndpointsCarryNoCorsHeadersAtAll() throws Exception {
        startWithOrigins(ALLOWED);

        HttpResponse<String> preflight = preflight(
                AdminHandlers.BOOTSTRAP_PATH, ALLOWED, "POST", "content-type," + AdminHandlers.ADMIN_TOKEN_HEADER);

        assertTrue(header(preflight, "Access-Control-Allow-Origin").isEmpty(),
                "the admin token provisions games and mints seats; it must never become reachable "
                        + "from a page the browser happened to load");
    }

    @Test
    void theAdminPathIsUnaffectedByCorsBeingConfigured() throws Exception {
        startWithOrigins(ALLOWED);

        // Still gated by the admin token exactly as before — enabling CORS must not have quietly
        // changed the admin surface in either direction.
        HttpResponse<String> response = CLIENT.send(
                HttpRequest.newBuilder(uri(AdminHandlers.BOOTSTRAP_PATH))
                        .POST(HttpRequest.BodyPublishers.ofString("{}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(401, response.statusCode(), response.body());
    }

    // --- off by default ------------------------------------------------------------------------------

    @Test
    void withNoConfiguredOriginsNothingAboutTheWireChanges() throws Exception {
        startWithOrigins(null);

        HttpResponse<String> simple = CLIENT.send(
                HttpRequest.newBuilder(uri("/api/status")).header("Origin", ALLOWED).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, simple.statusCode(), "the API itself must keep working without CORS");
        assertTrue(header(simple, "Access-Control-Allow-Origin").isEmpty(),
                "an unset SCBG_CORS_ALLOWED_ORIGINS must reproduce the pre-CORS behavior exactly — "
                        + "the plugin is not registered at all");
        assertFalse(simple.headers().map().keySet().stream()
                        .anyMatch(name -> name.toLowerCase().startsWith("access-control-")),
                "no CORS header of any kind may appear when none were configured");
    }

    // --- helpers --------------------------------------------------------------------------------------

    private URI uri(String path) {
        return URI.create("http://localhost:" + running.port() + path);
    }

    private HttpResponse<String> preflight(String path, String origin, String method, String headers)
            throws Exception {
        return CLIENT.send(
                HttpRequest.newBuilder(uri(path))
                        .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                        .header("Origin", origin)
                        .header("Access-Control-Request-Method", method)
                        .header("Access-Control-Request-Headers", headers)
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static Optional<String> header(HttpResponse<String> response, String name) {
        return response.headers().firstValue(name);
    }
}
