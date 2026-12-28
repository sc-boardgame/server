package scboardgame.server.stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import engine.catalog.CatalogFixtures;
import engine.state.PlayerId;
import io.javalin.Javalin;
import jakarta.servlet.http.HttpServletRequest;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pcollections.TreePVector;
import scboardgame.server.auth.InMemorySeats;
import scboardgame.server.auth.Seats;
import scboardgame.server.bootstrap.Bootstrap;
import scboardgame.server.host.GameHost;
import scboardgame.server.host.InMemoryJournal;
import scboardgame.server.host.Journal;
import scboardgame.server.http.HttpErrorHandling;

/** How a stream ends: when the connection is lost, when a seat has too many, when the seat gets a new token. */
@Timeout(60)
class SseStreamsTest {

    private static final long KEEPALIVE_MILLIS = 100;

    private final BlockingQueue<HttpServletRequest> requests = new LinkedBlockingQueue<>();
    private final List<InputStream> connections = new ArrayList<>();
    private HttpClient client;
    private GameHost host;
    private Seats seats;
    private PlayerId seat;
    private SseChannel channel;
    private Javalin app;

    @BeforeEach
    void startServer() {
        Bootstrap.Provisioned game = Bootstrap.twoPlayerBaseGame(4242L);
        host = new GameHost(CatalogFixtures.m1Stub(), game.state(), new InMemoryJournal(
                new Journal.Seed(TreePVector.from(game.seats()), game.ruleset(), game.seed())));
        seats = InMemorySeats.mint(game.seats());
        seat = game.seats().getFirst();
        channel = new SseChannel(host, seats, 64, SseChannel.PATH, 100, KEEPALIVE_MILLIS);
        app = Javalin.create(config -> {
            config.routes.before(SseChannel.PATH, ctx -> requests.add(ctx.req()));
            channel.register(config.routes);
            HttpErrorHandling.register(config.routes);
        });
        app.start(0);
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void stopServer() throws IOException {
        for (InputStream connection : connections) {
            connection.close();
        }
        client.shutdownNow();
        app.stop();
        host.close();
    }

    /** Jetty ends the request of a lost connection by itself, and its response is gone after that. */
    @Test
    void aStreamWhoseRequestIsAlreadyOverEndsInsteadOfFailingWithoutEnd() throws Exception {
        Set<Thread> ofOtherTests = threadsHandlingStreams();
        open();
        HttpServletRequest request = requests.poll(5, TimeUnit.SECONDS);
        assertNotNull(request);

        request.getAsyncContext().complete();
        Thread.sleep(5 * KEEPALIVE_MILLIS);

        for (int i = 0; i < 20; i++) {
            Set<Thread> busy = threadsHandlingStreams();
            busy.removeAll(ofOtherTests);
            assertEquals(Set.of(), busy, "a thread is still busy with the ended stream");
            Thread.sleep(20);
        }
    }

    @Test
    void theOldestStreamOfASeatIsClosedWhenItHasTooMany() throws Exception {
        BufferedReader oldest = open();
        List<BufferedReader> others = new ArrayList<>();
        for (int i = 0; i < SseChannel.MAX_STREAMS_PER_SEAT; i++) {
            others.add(open());
        }

        assertTrue(ends(oldest));
        for (BufferedReader other : others) {
            assertNotNull(other.readLine());
        }
    }

    @Test
    void aNewTokenClosesTheStreamsOfThatSeatOnly() throws Exception {
        BufferedReader mine = open();
        String otherToken = seats.tokensByPlayer().entrySet().stream()
                .filter(entry -> !entry.getKey().equals(seat)).findFirst().orElseThrow().getValue();
        BufferedReader others = open(otherToken);

        seats.replaceToken(seat, "x".repeat(43));
        channel.disconnect(seat);

        assertTrue(ends(mine));
        assertNotNull(others.readLine());
    }

    private static boolean ends(BufferedReader stream) throws IOException {
        String line;
        do {
            line = stream.readLine();
        } while (line != null);
        assertNull(line);
        return true;
    }

    private static Set<Thread> threadsHandlingStreams() {
        return Thread.getAllStackTraces().entrySet().stream()
                .filter(entry -> Arrays.stream(entry.getValue()).anyMatch(frame ->
                        frame.getClassName().startsWith("io.javalin.http.servlet.JavalinServlet")
                                || frame.getClassName().equals(SseChannel.class.getName())))
                .map(Map.Entry::getKey)
                .collect(Collectors.toSet());
    }

    private BufferedReader open() throws Exception {
        return open(seats.tokensByPlayer().get(seat));
    }

    private BufferedReader open(String token) throws Exception {
        HttpResponse<InputStream> response = client.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + app.port() + SseChannel.PATH))
                        .timeout(Duration.ofSeconds(10))
                        .header("Accept", "text/event-stream")
                        .header("Authorization", "Bearer " + token)
                        .build(),
                HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, response.statusCode());
        connections.add(response.body());
        return new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8));
    }
}
