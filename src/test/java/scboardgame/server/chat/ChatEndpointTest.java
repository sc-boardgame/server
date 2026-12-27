package scboardgame.server.chat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import engine.state.PlayerId;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import scboardgame.server.ServerMain;
import scboardgame.server.bootstrap.Bootstrap;

/** The chat over HTTP, against a real server. */
class ChatEndpointTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final HttpClient http = HttpClient.newHttpClient();
    private ServerMain.Running running;

    @BeforeEach
    void start() {
        running = ServerMain.start(0, 4242L);
    }

    @AfterEach
    void stop() {
        running.stop();
    }

    @Test
    void aMessageReachesTheOtherSeatsStreamAndIsReadBack() throws Exception {
        HttpResponse<InputStream> stream = http.send(as(Bootstrap.PLAYER_TWO, "/api/events").header("Accept", "text/event-stream").GET().build(),
                HttpResponse.BodyHandlers.ofInputStream());
        try (BufferedReader lines = new BufferedReader(new InputStreamReader(stream.body(), StandardCharsets.UTF_8))) {
            assertEquals(": ok", lines.readLine());
            CompletableFuture<String> frame = CompletableFuture.supplyAsync(() -> frame(lines));

            HttpResponse<String> said = say(Bootstrap.PLAYER_ONE, "{\"text\":\"En taro Adun!\"}");
            assertEquals(200, said.statusCode(), said.body());
            JsonNode message = MAPPER.readTree(said.body()).get("message");
            assertEquals("player1", message.get("from").textValue());
            assertEquals("En taro Adun!", message.get("text").textValue());
            assertFalse(message.get("ai").booleanValue());

            String received = frame.get(10, TimeUnit.SECONDS);
            assertTrue(received.startsWith("event: chat\n"), received);
            assertFalse(received.contains("id:"), "a chat message must not move Last-Event-ID: " + received);
            assertEquals(message, MAPPER.readTree(received.substring(received.indexOf("data: ") + 6)).get("message"));

            assertEquals(message, read(Bootstrap.PLAYER_TWO, "").get(0));
            assertEquals(0, read(Bootstrap.PLAYER_TWO, "?after=" + message.get("id").longValue()).size());
        }
    }

    @Test
    void theChatIsNoPartOfTheGame() throws Exception {
        say(Bootstrap.PLAYER_ONE, "{\"text\":\"hello\",\"ai\":true}");
        assertTrue(read(Bootstrap.PLAYER_ONE, "").get(0).get("ai").booleanValue());
        assertEquals(0, running.host().watermark());
        assertEquals(0, running.host().journal().size());
    }

    @Test
    void onlySeatsChatAndOnlyWithText() throws Exception {
        URI chat = uri("/api/chat");
        assertEquals(401, http.send(HttpRequest.newBuilder(chat).GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode());
        assertEquals(401, http.send(HttpRequest.newBuilder(chat).POST(HttpRequest.BodyPublishers.ofString("{\"text\":\"x\"}")).build(),
                HttpResponse.BodyHandlers.ofString()).statusCode());
        assertEquals(400, say(Bootstrap.PLAYER_ONE, "").statusCode());
        assertEquals(400, say(Bootstrap.PLAYER_ONE, "{").statusCode());
        assertEquals(400, say(Bootstrap.PLAYER_ONE, "{\"text\":7}").statusCode());
        assertEquals(400, say(Bootstrap.PLAYER_ONE, "{\"text\":\"  \"}").statusCode());
        assertEquals(400, http.send(as(Bootstrap.PLAYER_ONE, "/api/chat?after=x").GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode());
        assertEquals(0, read(Bootstrap.PLAYER_ONE, "").size());
    }

    @Test
    void tooManyMessagesAreAnsweredWithWhenToTryAgain() throws Exception {
        for (int i = 0; i < ChatRoom.BURST; i++) {
            assertEquals(200, say(Bootstrap.PLAYER_ONE, "{\"text\":\"spam\"}").statusCode());
        }
        HttpResponse<String> refused = say(Bootstrap.PLAYER_ONE, "{\"text\":\"spam\"}");
        assertEquals(429, refused.statusCode(), refused.body());
        assertEquals("10", refused.headers().firstValue("Retry-After").orElseThrow());
        assertTrue(MAPPER.readTree(refused.body()).get("error").textValue().contains("wait"));
    }

    private static String frame(BufferedReader lines) {
        StringBuilder frame = new StringBuilder();
        try {
            String line;
            while ((line = lines.readLine()) != null && !(line.isEmpty() && !frame.isEmpty())) {
                if (!line.isEmpty()) {
                    frame.append(line).append('\n');
                }
            }
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return frame.toString();
    }

    private JsonNode read(PlayerId seat, String query) throws Exception {
        HttpResponse<String> response = http.send(as(seat, "/api/chat" + query).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        return MAPPER.readTree(response.body()).get("messages");
    }

    private HttpResponse<String> say(PlayerId seat, String body) throws Exception {
        return http.send(as(seat, "/api/chat").POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder as(PlayerId seat, String path) {
        return HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + running.seats().tokensByPlayer().get(seat));
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + running.port() + path);
    }
}
