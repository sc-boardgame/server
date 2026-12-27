package scboardgame.server.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import engine.catalog.Faction;
import engine.command.Command;
import engine.state.PlayerId;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import scboardgame.server.ServerMain;
import scboardgame.server.bootstrap.GameConfig;
import scboardgame.server.host.GameHost;
import scboardgame.server.host.GameStatus;
import scboardgame.server.persistence.PersistenceConfig;
import scboardgame.server.stream.SseChannel;

/** Trump Card over HTTP: Jim Raynor's seat decides for the Overmind nobody plays, and nobody else's does. */
class OvermindSeatTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    private final ServerMain.Running running = ServerMain.start(0, 7, SseChannel.DEFAULT_SUBSCRIBER_CAPACITY,
            PersistenceConfig.fromMap(Map.of()), GameConfig.fromMap(Map.of(
                    GameConfig.PLAYERS, "player1,player2,player3", GameConfig.SEED, "7",
                    GameConfig.RULESET, "{\"broodWar\":true,\"variants\":[\"TRUMP_CARD\"]}")));

    @AfterEach
    void stopServer() {
        running.stop();
    }

    @Test
    void raynorsSeatActsForTheOvermindOnHisTurn() throws Exception {
        GameHost host = running.host();
        while (host.status().phase() == GameStatus.Phase.SETUP) {
            for (PlayerId seat : running.players()) {
                List<Command> offered = host.legalCommands(seat);
                if (!offered.isEmpty()) {
                    host.submit(seat, offered.get(0));
                }
            }
        }
        PlayerId raynor = host.currentState().players().values().stream()
                .filter(player -> player.faction() == Faction.RAYNOR).findFirst().orElseThrow().id();
        PlayerId other = running.players().stream().filter(seat -> !seat.equals(raynor)).findFirst().orElseThrow();

        String overmind = get("/api/view", raynor).get("view").get("player").asText();
        assertNotEquals(raynor.leader(), overmind);
        assertEquals(other.leader(), get("/api/view", other).get("view").get("player").asText());
        assertEquals(raynor.leader(), get("/api/status", other).get("currentPlayer").asText());
        assertEquals(0, get("/api/legal-commands", other).get("commands").size());

        JsonNode commands = get("/api/legal-commands", raynor).get("commands");
        assertTrue(commands.size() > 0);
        assertEquals(overmind, commands.get(0).get("player").asText());
        assertEquals(403, post(other, commands.get(0)));
        assertEquals(200, post(raynor, commands.get(0)));
    }

    private JsonNode get(String path, PlayerId seat) throws Exception {
        HttpResponse<String> response = CLIENT.send(request(path, seat).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        return MAPPER.readTree(response.body());
    }

    private int post(PlayerId seat, JsonNode command) throws Exception {
        return CLIENT.send(request("/api/commands", seat).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(command.toString())).build(),
                HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    private HttpRequest.Builder request(String path, PlayerId seat) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + running.port() + path))
                .header("Authorization", "Bearer " + running.seats().tokensByPlayer().get(seat));
    }
}
