package scboardgame.server.http;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.javalin.http.Context;
import io.javalin.router.JavalinDefaultRoutingApi;
import scboardgame.server.codec.DecodeError;
import scboardgame.server.codec.OutboundJson;

/**
 * Central mapping from the well-known control-flow exceptions to HTTP status + a small JSON error
 * body ({@code {"apiVersion":1,"error":"<message>"}}). Registered once in {@code ServerMain}
 * against the whole {@code Javalin} app, so every handler can just {@code throw} rather than
 * repeat the same {@code try/catch}-then-respond boilerplate.
 *
 * <ul>
 *   <li>{@link DecodeError} (S2, thrown by {@code CommandCodec.decode}) → 400: malformed body,
 *       never a partial {@code Command} reaching the engine;
 *   <li>{@link UnauthorizedException} → 401: missing/invalid bearer token;
 *   <li>{@link ForbiddenException} → 403: well-formed command, wrong player.
 * </ul>
 *
 * <p>422 (engine rule refusal), 503 and 409 (persistence P2's durability/fencing failures) are all
 * handled inline in {@link CommandHandler} instead — each is a normal, expected {@code SubmitResult}
 * outcome, not an exceptional one, so none belongs in this exception-to-status table. 409, reserved
 * through S6 for "a genuine future state-conflict", is now exactly that: two containers live for
 * one game.
 */
public final class HttpErrorHandling {

    private HttpErrorHandling() {
    }

    public static void register(JavalinDefaultRoutingApi routes) {
        routes.exception(DecodeError.class, (e, ctx) -> respond(ctx, 400, e.getMessage()));
        routes.exception(UnauthorizedException.class, (e, ctx) -> respond(ctx, 401, e.getMessage()));
        routes.exception(ForbiddenException.class, (e, ctx) -> respond(ctx, 403, e.getMessage()));
    }

    private static void respond(Context ctx, int status, String message) {
        ObjectNode body = OutboundJson.mapper().createObjectNode();
        body.put("apiVersion", OutboundJson.API_VERSION);
        body.put("error", message);
        ctx.status(status).json(body);
    }
}
