package scboardgame.server.clock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import engine.command.Command;
import engine.state.PlayerId;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import scboardgame.server.ServerMain;
import scboardgame.server.bootstrap.AdminHandlers;
import scboardgame.server.bootstrap.Bootstrap;
import scboardgame.server.bootstrap.GameConfig;
import scboardgame.server.codec.CommandCodec;
import scboardgame.server.persistence.PersistenceConfig;
import scboardgame.server.stream.SseChannel;

/** The clocks over HTTP, against a real server. */
class ClockEndpointTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TIMER = "{\"seconds\":60,\"extensions\":{\"start\":2,\"max\":5,\"everyTurns\":3}}";

    private final HttpClient http = HttpClient.newHttpClient();
    private ServerMain.Running running;

    private void start(Map<String, String> env) {
        running = ServerMain.start(0, 4242L, SseChannel.DEFAULT_SUBSCRIBER_CAPACITY,
                PersistenceConfig.fromMap(Map.of()), GameConfig.fromMap(env));
    }

    @AfterEach
    void stop() {
        running.stop();
    }

    @Test
    void everyStreamBeginsWithTheClocks() throws Exception {
        start(Map.of(ClockConfig.TURN_TIMER, TIMER));
        try (BufferedReader lines = new BufferedReader(new InputStreamReader(
                http.send(as(Bootstrap.PLAYER_TWO, "/api/events").header("Accept", "text/event-stream").GET().build(), HttpResponse.BodyHandlers.ofInputStream()).body(),
                StandardCharsets.UTF_8))) {
            assertEquals(": ok", lines.readLine());
            assertEquals("event: clocks", lines.readLine());
            JsonNode clocks = MAPPER.readTree(lines.readLine().substring("data: ".length())).get("clocks");
            assertEquals("", lines.readLine(), "without an id, which would move Last-Event-ID");
            assertTrue(clocks.get("gameLeftMs").isNull());
            assertEquals(60, clocks.get("turn").get("seconds").intValue());
            assertFalse(clocks.get("turn").get("started").booleanValue());
            assertEquals("player1", clocks.get("seats").get(0).get("player").textValue());
            assertEquals("HUMAN", clocks.get("seats").get(0).get("by").textValue());
            assertEquals(2, clocks.get("seats").get(0).get("extensions").intValue());
            assertTrue(clocks.get("seats").get(0).get("leftMs").isNull());
            assertTrue(clocks.get("vote").isNull());
        }
    }

    @Test
    void afterTheGameTimerNoCommandIsTakenAndTheGameIsOver() throws Exception {
        start(Map.of(ClockConfig.GAME_ENDS_AT, Instant.now().minusSeconds(1).toString()));
        for (int i = 0; i < 100 && !running.clocks().timeUp(); i++) {
            Thread.sleep(50);
        }
        PlayerId mover = Bootstrap.PLAYER_ONE;
        String command = CommandCodec.encode(running.host().legalCommands(mover).isEmpty()
                ? running.host().legalCommands(Bootstrap.PLAYER_TWO).getFirst()
                : running.host().legalCommands(mover).getFirst()).toString();
        mover = new PlayerId(MAPPER.readTree(command).get("player").textValue());
        HttpResponse<String> refused = post(mover, "/api/commands", command);
        assertEquals(409, refused.statusCode(), refused.body());
        assertFalse(MAPPER.readTree(refused.body()).get("retryable").booleanValue());

        JsonNode status = MAPPER.readTree(get("/api/status").body());
        assertEquals("GAME_OVER", status.get("phase").textValue());
        assertTrue(status.get("timeUp").booleanValue());
        assertTrue(status.get("currentPlayer").isNull());
        assertEquals(0, running.host().watermark());
    }

    @Test
    void votesAreCheckedAndTheOfferIsOnlyForTheManager() throws Exception {
        start(Map.of(ClockConfig.TURN_TIMER, TIMER));
        assertEquals(401, get("/api/clocks").statusCode());
        assertEquals(400, post(Bootstrap.PLAYER_ONE, "/api/clocks/vote", "{").statusCode());
        assertEquals(400, post(Bootstrap.PLAYER_ONE, "/api/clocks/vote", "{\"choice\":\"KEEP\"}").statusCode());
        assertEquals(400, post(Bootstrap.PLAYER_ONE, "/api/clocks/vote",
                "{\"choice\":\"AI\",\"key\":\"sk-ant-SECRET\"}").statusCode(), "a provider, never the key itself");
        assertEquals(409, post(Bootstrap.PLAYER_ONE, "/api/clocks/vote", "{\"choice\":\"AI\",\"key\":\"openai\"}").statusCode());
        assertEquals(200, post(Bootstrap.PLAYER_ONE, "/api/clocks/back", "").statusCode());

        assertEquals(401, get("/admin/seats").statusCode());
        JsonNode seats = adminSeats();
        String first = running.host().legalCommands(Bootstrap.PLAYER_ONE).isEmpty() ? "player2" : "player1";
        assertEquals("[]", seats.get("aiWanted").toString());
        assertEquals("[{\"player\":\"" + first + "\",\"turn\":0}]", seats.get("waitingFor").toString());
        assertEquals(0, MAPPER.readTree(get("/api/status").body()).get("aiWanted").size());
    }

    private JsonNode adminSeats() throws Exception {
        return MAPPER.readTree(http.send(HttpRequest.newBuilder(uri("/admin/seats"))
                .header(AdminHandlers.ADMIN_TOKEN_HEADER, running.adminToken()).build(), HttpResponse.BodyHandlers.ofString()).body());
    }

    private Instant idleSince() throws Exception {
        return Instant.parse(adminSeats().get("idleSince").textValue());
    }

    @Test
    void aGameIsIdleSinceTheLastMoveMessageOrVisit() throws Exception {
        start(Map.of());
        Instant begun = idleSince();
        assertEquals(begun, idleSince());

        assertEquals(200, post(Bootstrap.PLAYER_ONE, "/api/chat", "{\"text\":\"hello\"}").statusCode());
        Instant written = idleSince();
        assertTrue(written.isAfter(begun));

        PlayerId mover = choosesNow();
        assertEquals(200, post(mover, "/api/commands", CommandCodec.encode(running.host().legalCommands(mover).getFirst()).toString()).statusCode());
        Instant moved = idleSince();
        assertTrue(moved.isAfter(written));

        try (InputStream stream = http.send(as(Bootstrap.PLAYER_TWO, "/api/events").header("Accept", "text/event-stream").GET().build(),
                HttpResponse.BodyHandlers.ofInputStream()).body()) {
            stream.read();
            assertTrue(adminSeats().get("idleSince").isNull(), "player2 has it open");
            tellWhoPlays(Bootstrap.PLAYER_TWO, true);
        }
        for (int i = 0; i < 100 && adminSeats().get("idleSince").isNull(); i++) {
            Thread.sleep(50);
        }
        Instant left = idleSince();
        assertTrue(left.isAfter(moved));

        String token = running.seats().tokensByPlayer().get(Bootstrap.PLAYER_TWO);
        try (InputStream stream = http.send(HttpRequest.newBuilder(uri("/api/events")).header("Authorization", "Bearer " + token)
                .header("Accept", "text/event-stream").GET().build(), HttpResponse.BodyHandlers.ofInputStream()).body()) {
            stream.read();
            assertEquals(left, idleSince(), "an AI does not count");
        }
    }

    private void tellWhoPlays(PlayerId seat, boolean ai) throws Exception {
        String token = running.seats().tokensByPlayer().get(seat);
        HttpResponse<String> told = http.send(HttpRequest.newBuilder(uri("/admin/seats/" + seat.leader() + "/token"))
                .header(AdminHandlers.ADMIN_TOKEN_HEADER, running.adminToken())
                .PUT(HttpRequest.BodyPublishers.ofString("{\"token\":\"" + token + "\",\"ai\":" + ai + "}")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(204, told.statusCode(), told.body());
    }

    private PlayerId choosesNow() {
        return running.seats().tokensByPlayer().keySet().stream()
                .filter(seat -> !running.host().legalCommands(seat).isEmpty()).findFirst().orElseThrow();
    }

    @Test
    void anAiChoosesItsFactionAfterThePeople() throws Exception {
        start(Map.of(GameConfig.PLAYERS, "player1,player2,player3", GameConfig.SEED, "4242",
                GameConfig.RULESET, "{\"broodWar\":true,\"variants\":[\"AI_FACTIONS_LAST\"]}"));
        PlayerId first = choosesNow();

        tellWhoPlays(first, true);
        PlayerId second = choosesNow();
        assertNotEquals(first, second);

        tellWhoPlays(first, false);
        assertEquals(first, choosesNow(), "a person took the seat");

        tellWhoPlays(first, true);
        for (int people = 0; people < 2; people++) {
            PlayerId person = choosesNow();
            assertNotEquals(first, person);
            assertEquals(200, post(person, "/api/commands",
                    CommandCodec.encode(running.host().legalCommands(person).getFirst()).toString()).statusCode());
        }
        assertEquals(first, choosesNow());
    }

    @Test
    void withoutTheOptionAnAiChoosesInItsTurn() throws Exception {
        start(Map.of());
        PlayerId first = choosesNow();

        tellWhoPlays(first, true);

        assertEquals(first, choosesNow());
        assertEquals(0, running.host().watermark());
    }

    @Test
    void theServerIsToldWhichSeatsAreAisWithTheirTokens() throws Exception {
        start(Map.of(ClockConfig.TURN_TIMER, TIMER));
        assertEquals(0, MAPPER.readTree(get("/api/status").body()).get("ai").size());
        tellWhoPlays(Bootstrap.PLAYER_TWO, true);
        assertEquals("[\"player2\"]", MAPPER.readTree(get("/api/status").body()).get("ai").toString());
        assertEquals(200, post(Bootstrap.PLAYER_TWO, "/api/clocks/back", "").statusCode(), "the same token still works");
        for (int i = 0; i < 50 && !byOfPlayerTwo().equals("AI"); i++) {
            Thread.sleep(50);
        }
        assertEquals("AI", byOfPlayerTwo());
    }

    @Test
    void afterForfeitingASeatWatchesButPlaysNoMore() throws Exception {
        start(Map.of());
        String other = CommandCodec.encode(new Command.Forfeit(Bootstrap.PLAYER_TWO)).toString();
        assertEquals(403, post(Bootstrap.PLAYER_ONE, "/api/commands", other).statusCode(), "only one's own seat");
        assertEquals("[]", MAPPER.readTree(get("/api/status").body()).get("forfeited").toString());

        assertEquals(200, post(Bootstrap.PLAYER_TWO, "/api/commands", other).statusCode());
        JsonNode status = MAPPER.readTree(get("/api/status").body());
        assertEquals("[\"player2\"]", status.get("forfeited").toString());
        assertEquals("GAME_OVER", status.get("phase").textValue());
        assertEquals(409, post(Bootstrap.PLAYER_TWO, "/api/commands", other).statusCode());
        assertEquals("{\"apiVersion\":1,\"commands\":[]}", http.send(
                as(Bootstrap.PLAYER_TWO, "/api/legal-commands").build(), HttpResponse.BodyHandlers.ofString()).body());
        assertEquals(200, http.send(
                as(Bootstrap.PLAYER_TWO, "/api/view").build(), HttpResponse.BodyHandlers.ofString()).statusCode());
    }

    @Test
    void anAiAsksToGiveUpAndItsOpponentAgrees() throws Exception {
        start(Map.of());
        assertEquals(409, post(Bootstrap.PLAYER_TWO, "/api/clocks/forfeit", "").statusCode(), "not known as an AI");
        http.send(HttpRequest.newBuilder(uri("/admin/seats/player2/token"))
                .header(AdminHandlers.ADMIN_TOKEN_HEADER, running.adminToken())
                .PUT(HttpRequest.BodyPublishers.ofString("{\"token\":\""
                        + running.seats().tokensByPlayer().get(Bootstrap.PLAYER_TWO) + "\",\"ai\":true}")).build(),
                HttpResponse.BodyHandlers.ofString());
        HttpResponse<String> asked = post(Bootstrap.PLAYER_TWO, "/api/clocks/forfeit", "");
        assertEquals(200, asked.statusCode(), asked.body());
        assertEquals("[{\"player\":\"player2\",\"voters\":[\"player1\"],\"voted\":[]}]",
                MAPPER.readTree(asked.body()).get("clocks").get("forfeitOffers").toString());

        assertEquals(400, post(Bootstrap.PLAYER_ONE, "/api/clocks/forfeit/vote", "{\"player\":\"player2\"}").statusCode());
        assertEquals(409, post(Bootstrap.PLAYER_ONE, "/api/clocks/forfeit/vote", "{\"player\":\"nobody\",\"accept\":true}").statusCode());
        assertEquals(200, post(Bootstrap.PLAYER_ONE, "/api/clocks/forfeit/vote", "{\"player\":\"player2\",\"accept\":true}").statusCode());
        for (int i = 0; i < 50 && !MAPPER.readTree(get("/api/status").body()).get("phase").textValue().equals("GAME_OVER"); i++) {
            Thread.sleep(50);
        }
        assertEquals("[\"player2\"]", MAPPER.readTree(get("/api/status").body()).get("forfeited").toString());
    }

    private String byOfPlayerTwo() throws Exception {
        HttpResponse<String> clocks = http.send(as(Bootstrap.PLAYER_ONE, "/api/clocks").build(), HttpResponse.BodyHandlers.ofString());
        return MAPPER.readTree(clocks.body()).get("clocks").get("seats").get(1).get("by").textValue();
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(uri(path)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(PlayerId seat, String path, String body) throws Exception {
        return http.send(as(seat, path).POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder as(PlayerId seat, String path) {
        return HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + running.seats().tokensByPlayer().get(seat));
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + running.port() + path);
    }
}
