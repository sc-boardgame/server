package scboardgame.server.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import engine.command.Command;
import engine.state.PlayerId;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import scboardgame.server.ServerMain;
import scboardgame.server.host.GameHost;
import scboardgame.server.host.GameStatus;

/**
 * S5's {@code GET /api/view} end-to-end: seat token → {@link PlayerId} viewpoint (never a query
 * parameter), a redacted {@code PlayerView} plus its resume {@code seq} watermark, and the same
 * seat-token 401 the rest of the control/read surface already enforces. Drives the underlying
 * {@link GameHost} directly to advance the game (mirrors {@code SseChannelTest}'s own reasoning:
 * {@code HttpServerTest}, S3, already proves the control endpoint works over HTTP, so this phase's
 * own new surface — {@code /api/view} — is what needs a real-socket test here).
 */
class ViewHandlerTest {

    private static final long SEED = 4242L;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    private ServerMain.Running running;

    @AfterEach
    void stopServer() {
        if (running != null) {
            running.stop();
        }
    }

    @Test
    void missingBearerTokenIsUnauthorized() throws Exception {
        running = ServerMain.start(0, SEED);
        HttpResponse<String> response = get(null);
        assertEquals(401, response.statusCode(), response.body());
    }

    @Test
    void unknownBearerTokenIsUnauthorized() throws Exception {
        running = ServerMain.start(0, SEED);
        HttpResponse<String> response = get("not-a-real-token");
        assertEquals(401, response.statusCode(), response.body());
    }

    @Test
    void returnsARedactedViewAndAWatermarkMatchingTheHostAtCallTime() throws Exception {
        running = ServerMain.start(0, SEED);
        PlayerId seat = running.players().get(0);
        String token = running.seats().tokensByPlayer().get(seat);

        driveOneCommand();
        long expectedWatermark = running.host().watermark();

        JsonNode body = parse(get(token));

        assertEquals(1, body.get("apiVersion").asInt());
        assertEquals(expectedWatermark, body.get("seq").asLong(),
                "the watermark in the response must match the host's watermark at the moment the "
                        + "view was computed (no other command was submitted in between)");
        JsonNode view = body.get("view");
        assertTrue(view.isObject());
        assertEquals(seat.leader(), view.get("player").asText());
    }

    @Test
    void twoSeatsGetDivergentlyRedactedViewsOfTheSameWatermark() throws Exception {
        running = ServerMain.start(0, SEED);
        List<PlayerId> seats = running.players();
        PlayerId playerOne = seats.get(0);
        PlayerId playerTwo = seats.get(1);

        // Drive far enough that Setup's StartingHandDrawn has fired for both seats, so each has a
        // genuinely non-empty hand to redact (M6.8's real per-viewer divergence, same event the
        // S4 SseChannelTest divergence test uses).
        driveUntilBothHandsAreNonEmpty();

        JsonNode viewOne = parse(get(running.seats().tokensByPlayer().get(playerOne))).get("view");
        JsonNode viewTwo = parse(get(running.seats().tokensByPlayer().get(playerTwo))).get("view");

        JsonNode ownHandOne = viewOne.get("state").get("players");
        JsonNode ownHandTwo = viewTwo.get("state").get("players");

        assertTrue(findHandSize(ownHandOne, playerOne) > 0, "seat one's own view must show its own hand in full");
        assertEquals(0, findHandSize(ownHandOne, playerTwo), "seat one's view must never show seat two's hand contents");
        assertTrue(findHandSize(ownHandTwo, playerTwo) > 0, "seat two's own view must show its own hand in full");
        assertEquals(0, findHandSize(ownHandTwo, playerOne), "seat two's view must never show seat one's hand contents");

        // The opaque count survives redaction on both sides.
        assertTrue(findHandSizeCount(viewOne, playerTwo) > 0, "the redacted hand must still be visible as a count");
        assertTrue(findHandSizeCount(viewTwo, playerOne) > 0, "the redacted hand must still be visible as a count");
    }

    private void driveOneCommand() {
        List<PlayerId> seats = running.players();
        GameHost host = running.host();
        for (PlayerId seat : seats) {
            List<Command> offered = host.legalCommands(seat);
            if (!offered.isEmpty()) {
                host.submit(seat, offered.get(0));
                return;
            }
        }
    }

    private void driveUntilBothHandsAreNonEmpty() {
        GameHost host = running.host();
        List<PlayerId> seats = running.players();
        int guard = 20_000;
        while (guard-- > 0) {
            boolean bothNonEmpty = seats.stream().allMatch(seat -> {
                engine.state.Player player = host.currentState().players().get(seat);
                return player != null && player.hand().size() > 0;
            });
            if (bothNonEmpty) {
                return;
            }
            if (host.status().phase() == GameStatus.Phase.GAME_OVER) {
                throw new IllegalStateException("game ended before both seats ever drew a starting hand");
            }
            PlayerId actor = null;
            List<Command> offered = null;
            for (PlayerId seat : seats) {
                List<Command> candidates = host.legalCommands(seat);
                if (!candidates.isEmpty()) {
                    actor = seat;
                    offered = candidates;
                    break;
                }
            }
            if (actor == null) {
                throw new IllegalStateException("stuck: no seat has any legal command");
            }
            GameHost.SubmitResult result = host.submit(actor, offered.get(0));
            if (!(result instanceof GameHost.Accepted)) {
                throw new IllegalStateException("a legal command was refused: " + result);
            }
        }
        throw new IllegalStateException("didn't reach nonempty hands for both seats within the guard");
    }

    private static int findHandSize(JsonNode players, PlayerId player) {
        for (JsonNode entry : players) {
            if (entry.get("key").asText().equals(player.leader())) {
                return entry.get("value").get("hand").size();
            }
        }
        throw new AssertionError("no player entry for " + player + " in " + players);
    }

    private static int findHandSizeCount(JsonNode view, PlayerId player) {
        for (JsonNode entry : view.get("handSizes")) {
            if (entry.get("key").asText().equals(player.leader())) {
                return entry.get("value").asInt();
            }
        }
        return 0;
    }

    private JsonNode parse(HttpResponse<String> response) throws Exception {
        assertEquals(200, response.statusCode(), "expected 200, got: " + response.body());
        return MAPPER.readTree(response.body());
    }

    private HttpResponse<String> get(String token) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl() + ViewHandler.PATH)).GET();
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String baseUrl() {
        return "http://localhost:" + running.port();
    }
}
