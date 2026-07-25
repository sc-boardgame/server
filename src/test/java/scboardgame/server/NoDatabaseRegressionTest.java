package scboardgame.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import org.junit.jupiter.api.Test;
import scboardgame.server.persistence.PersistenceConfig;

/**
 * P1's explicit regression gate (persistence/plan.md, P1 "Tests to write": "{@code ./gradlew
 * build} with no {@code SCBG_*} variables set runs the entire existing suite green, and {@code
 * ServerMain.start(0, seed)} still works with no database reachable. Assert this explicitly.").
 *
 * <p>Every other test in this suite already exercises {@link ServerMain#start(int, long)}
 * incidentally (e.g. {@code HttpServerTest}); this test exists specifically to make the "no
 * database anywhere in sight" property an assertion in its own right, not something merely implied
 * by every other test happening to pass. {@code ServerMain} imports nothing from {@code
 * scboardgame.server.persistence} at all as of P1 (verified by {@link
 * scboardgame.server.ArchitectureTest}'s facade-ban and JDBC-confinement rules, which import and
 * check {@code ServerMain} along with everything else in {@code scboardgame.server..}) — P1 wires
 * in no persistence at runtime; that is entirely P2's job.
 */
class NoDatabaseRegressionTest {

    @Test
    void defaultPersistenceModeFromTheRealEnvironmentIsMemory() {
        // Reads System.getenv() for real — this is the one place in the suite that deliberately
        // does *not* use PersistenceConfig.fromMap's test seam, because the property under test is
        // specifically "what does a completely untouched process environment resolve to".
        PersistenceConfig config = PersistenceConfig.fromEnvironment();
        assertEquals(PersistenceConfig.Mode.MEMORY, config.mode(),
                "this test environment must have no SCBG_PERSISTENCE set — if it does, that is "
                        + "itself a real finding: some other process/CI step is leaking persistence "
                        + "configuration into what should be a database-free test run");
    }

    @Test
    void serverStartsAndServesWithNoDatabaseAnywhereInSight() throws Exception {
        // Threads a fixed seed rather than System.nanoTime() (unlike ServerMain.main) purely for
        // test determinism; the seed value itself is irrelevant to what this test asserts.
        ServerMain.Running running = ServerMain.start(0, 424242L);
        try {
            HttpClient client = HttpClient.newHttpClient();
            HttpResponse<String> response = client.send(
                    HttpRequest.newBuilder(URI.create("http://localhost:" + running.port() + "/api/health"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());

            assertEquals(200, response.statusCode(),
                    "the server must start and answer HTTP requests with no SCBG_* configuration "
                            + "and no database reachable — persistence stays entirely out of the "
                            + "runtime path in P1 (plan.md §6 decision 5)");
        } finally {
            running.stop();
        }
    }

    @Test
    void memoryModeNeverRequiresAnyOfThePostgresVariables() {
        // An empty map (no SCBG_DB_URL/USER/PASSWORD at all) must still succeed for MEMORY — those
        // variables are only ever required in POSTGRES mode (PersistenceConfigTest covers that
        // failure path in detail; this asserts the flip side: MEMORY's construction never demands them).
        PersistenceConfig config = PersistenceConfig.fromMap(Map.of());
        assertNull(config.url(), "MEMORY mode must never require SCBG_DB_URL to be set");
        assertEquals(PersistenceConfig.Mode.MEMORY, config.mode());
    }
}
