package scboardgame.server.http;

import com.fasterxml.jackson.databind.node.ObjectNode;
import engine.state.PlayerId;
import io.javalin.http.Context;
import io.javalin.router.JavalinDefaultRoutingApi;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import scboardgame.server.auth.Seats;
import scboardgame.server.codec.OutboundJson;

/**
 * Keeps one seat from taking the server away from the others: a seat may send {@link #BURST}
 * requests at once and {@link #PER_SECOND} a second after that, then it gets 429. That is far more
 * than a browser or an AI player needs, so it only stops a client that runs wild.
 */
public final class RequestLimit {

    static final int BURST = 500;
    static final int PER_SECOND = 50;

    private final Seats seats;
    private final LongSupplier nanos;
    private final Map<PlayerId, Allowance> allowances = new ConcurrentHashMap<>();

    public RequestLimit(Seats seats, LongSupplier nanos) {
        this.seats = seats;
        this.nanos = nanos;
    }

    /** After the plain {@code before} handlers, so that a browser can read the refusal: CORS is one of them. */
    public void register(JavalinDefaultRoutingApi routes) {
        routes.beforeMatched("/api/*", this::check);
    }

    private void check(Context ctx) {
        BearerAuth.seatOf(ctx, seats).ifPresent(seat -> {
            if (!allow(seat)) {
                ObjectNode body = OutboundJson.mapper().createObjectNode();
                body.put("apiVersion", OutboundJson.API_VERSION);
                body.put("error", "too many requests from this seat");
                ctx.header("Retry-After", "1").status(429).json(body).skipRemainingHandlers();
            }
        });
    }

    boolean allow(PlayerId seat) {
        return allowances.computeIfAbsent(seat, unused -> new Allowance(nanos.getAsLong())).take(nanos.getAsLong());
    }

    private static final class Allowance {
        private double left = BURST;
        private long at;

        Allowance(long at) {
            this.at = at;
        }

        synchronized boolean take(long now) {
            left = Math.min(BURST, left + Math.max(0, now - at) / 1e9 * PER_SECOND);
            at = now;
            if (left < 1) {
                return false;
            }
            left -= 1;
            return true;
        }
    }
}
