package scboardgame.server.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import engine.state.PlayerId;
import io.javalin.Javalin;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import scboardgame.server.auth.InMemorySeats;
import scboardgame.server.auth.Seats;

class RequestLimitTest {

    private static final PlayerId ONE = new PlayerId("player1");
    private static final PlayerId TWO = new PlayerId("player2");
    private static final String UI = "https://ui.example.com";

    private final AtomicLong nanos = new AtomicLong();
    private final Seats seats = InMemorySeats.mint(List.of(ONE, TWO));
    private final RequestLimit limit = new RequestLimit(seats, nanos::get);

    @Test
    void aSeatGetsItsBurstAndThenSoManyRequestsASecond() {
        spend(ONE);
        assertFalse(limit.allow(ONE));
        assertTrue(limit.allow(TWO), "one seat's flood is not another seat's problem");

        nanos.addAndGet(1_000_000_000L);
        for (int i = 0; i < RequestLimit.PER_SECOND; i++) {
            assertTrue(limit.allow(ONE));
        }
        assertFalse(limit.allow(ONE));
    }

    /** Without the CORS header a browser sees a network error instead of the reason. */
    @Test
    void theRefusalIsA429ThatABrowserMayRead() throws Exception {
        Javalin app = Javalin.create(config -> {
            config.bundledPlugins.enableCors(cors -> cors.addRule(rule -> {
                rule.path = "/api/*";
                rule.allowHost(UI);
            }));
            limit.register(config.routes);
            config.routes.get("/api/view", ctx -> ctx.result("the view"));
        }).start(0);
        try {
            spend(ONE);

            HttpResponse<String> refused = get(app, seats.tokensByPlayer().get(ONE));
            assertEquals(429, refused.statusCode());
            assertTrue(refused.body().contains("too many requests"), refused.body());
            assertEquals("1", refused.headers().firstValue("Retry-After").orElse(""));
            assertEquals(UI, refused.headers().firstValue("Access-Control-Allow-Origin").orElse(""));

            assertEquals("the view", get(app, seats.tokensByPlayer().get(TWO)).body());
        } finally {
            app.stop();
        }
    }

    private void spend(PlayerId seat) {
        for (int i = 0; i < RequestLimit.BURST; i++) {
            assertTrue(limit.allow(seat));
        }
    }

    private static HttpResponse<String> get(Javalin app, String token) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + app.port() + "/api/view"))
                    .header("Origin", UI).header("Authorization", "Bearer " + token).build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }
}
