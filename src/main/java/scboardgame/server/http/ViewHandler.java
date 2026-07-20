package scboardgame.server.http;

import com.fasterxml.jackson.databind.node.ObjectNode;
import engine.state.PlayerId;
import io.javalin.http.Context;
import io.javalin.router.JavalinDefaultRoutingApi;
import scboardgame.server.auth.Seats;
import scboardgame.server.codec.OutboundJson;
import scboardgame.server.host.GameHost;

/**
 * {@code GET /api/view} (S5, architecture.md §5.4/§6) — the bootstrap/reconnect endpoint: resolve
 * the seat token to a {@link PlayerId} viewpoint (never a query parameter — the same rule {@link
 * ReadHandlers#legalCommands} already follows), and hand back that seat's redacted {@link
 * engine.view.PlayerView} together with the {@code seq} watermark it was computed from.
 *
 * <p><b>Why the watermark must come from {@link GameHost#viewWithWatermark}, not two separate
 * calls:</b> a client uses this response's {@code seq} as the {@code Last-Event-ID} it resumes the
 * live stream from. If the view and the watermark were read as two independent {@code GameHost}
 * calls, a command could commit in between — the watermark would then reflect an event the view
 * never showed, and the client would resume the stream past a change it doesn't know about (a
 * silent gap; S5's Hazard A). {@code viewWithWatermark} reads both from the exact same {@code
 * current.get()}, so that race is structurally impossible.
 *
 * <p><b>Response shape:</b> {@code {"apiVersion":1,"seq":<long>,"view":<PlayerView JSON>}} (see
 * {@link OutboundJson#viewEnvelope(long, engine.view.PlayerView)}).
 */
public final class ViewHandler {

    /** The bootstrap/reconnect endpoint's path. */
    public static final String PATH = "/api/view";

    private final GameHost host;
    private final Seats seats;

    public ViewHandler(GameHost host, Seats seats) {
        this.host = host;
        this.seats = seats;
    }

    /** Registers {@code GET /api/view} on {@code routes}. */
    public void register(JavalinDefaultRoutingApi routes) {
        routes.get(PATH, this::handle);
    }

    private void handle(Context ctx) {
        PlayerId seat = BearerAuth.requireSeat(ctx, seats);
        GameHost.ViewSnapshot snapshot = host.viewWithWatermark(seat);
        ObjectNode body = OutboundJson.viewEnvelope(snapshot.watermark(), snapshot.view());
        ctx.json(body);
    }
}
