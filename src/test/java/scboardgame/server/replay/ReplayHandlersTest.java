package scboardgame.server.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import scboardgame.server.ServerMain;

class ReplayHandlersTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ServerMain.Running running;

    @BeforeEach
    void startServer() {
        running = ServerMain.start(0, 999L);
    }

    @AfterEach
    void stopServer() {
        running.stop();
    }

    @Test
    void aSeatIsRecordedForTheAdminToken() throws Exception {
        HttpResponse<String> summary = get("/admin/replay", running.adminToken());
        assertEquals(200, summary.statusCode(), summary.body());
        JsonNode body = MAPPER.readTree(summary.body());
        assertEquals(0, body.get("steps").asInt());
        assertTrue(body.get("winners").isEmpty());
        assertTrue(body.get("whole").asBoolean());

        String seat = body.get("players").get(0).asText();
        HttpResponse<String> recording = get("/admin/replay/" + seat, running.adminToken());
        assertEquals(200, recording.statusCode(), recording.body());
        assertEquals(seat, MAPPER.readTree(recording.body()).get("start").get("player").asText());
    }

    @Test
    void nobodyElseGetsIn() throws Exception {
        for (String path : new String[] {"/admin/replay", "/admin/replay/player1"}) {
            assertEquals(401, get(path, null).statusCode());
            assertEquals(401, get(path, "wrong").statusCode());
        }
    }

    @Test
    void anUnknownSeatIsNotFound() throws Exception {
        assertEquals(404, get("/admin/replay/nobody", running.adminToken()).statusCode());
    }

    private HttpResponse<String> get(String path, String token) throws Exception {
        HttpRequest.Builder request =
                HttpRequest.newBuilder(URI.create("http://localhost:" + running.port() + path));
        if (token != null) {
            request.header("X-Admin-Token", token);
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
