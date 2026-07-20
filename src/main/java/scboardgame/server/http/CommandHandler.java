package scboardgame.server.http;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import engine.command.Command;
import engine.state.PlayerId;
import engine.view.RedactedEvent;
import io.javalin.http.Context;
import io.javalin.router.JavalinDefaultRoutingApi;
import java.util.List;
import scboardgame.server.auth.CommandActor;
import scboardgame.server.codec.CommandCodec;
import scboardgame.server.codec.OutboundJson;
import scboardgame.server.host.GameHost;
import scboardgame.server.host.GameHostRegistry;

/**
 * {@code POST /api/commands} (architecture.md §2.3, §8) — the one control endpoint. Pipeline:
 *
 * <ol>
 *   <li>resolve the bearer token to a seat ({@link BearerAuth}; 401 if missing/invalid);
 *   <li>decode the request body via {@link CommandCodec#decode(String)} (400 on any {@code
 *       DecodeError} — malformed JSON, unknown type, missing/extra field, unparseable id);
 *   <li>assert the decoded command's own {@code player} component ({@link CommandActor#actorOf})
 *       equals the seat (403 otherwise — impersonation guard, architecture.md §6; this is
 *       orthogonal to engine legality);
 *   <li>{@link GameHost#submit(PlayerId, Command)}: {@code Accepted} → 200 + the caller's own
 *       redacted events, each tagged with its {@code seq}; {@code Refused} → 422 + {@link
 *       OutboundJson#rejectionEnvelope} (carries the governing {@code RuleId}).
 * </ol>
 *
 * <p><b>Response shape (200):</b> {@code {"apiVersion":1,"events":[{"seq":<long>,"event":<kind-
 * tagged RedactedEvent>}, ...]}} — a flat envelope with one {@code apiVersion} at the top, not a
 * nested {@code eventEnvelope} per entry (that shape is reserved for the S4 SSE stream, where each
 * delivery travels alone and needs its own envelope).
 *
 * <p><b>409 vs 422:</b> 409 is reserved for a genuine future state-conflict (none exists yet); an
 * engine rule refusal is always 422 Unprocessable Entity, per the phase doc's recommendation.
 *
 * <p><b>S6:</b> resolves the live {@code (GameHost, Seats)} pair from {@link GameHostRegistry}
 * fresh on every request (one {@link GameHostRegistry#current()} read per request, so a request is
 * never torn between an old and a new session) rather than capturing them at construction — the
 * seam that lets {@code POST /admin/bootstrap} replace the live game and have the very next
 * command land against it, with no server restart.
 */
public final class CommandHandler {

    private final GameHostRegistry registry;

    public CommandHandler(GameHostRegistry registry) {
        this.registry = registry;
    }

    /**
     * Registers this handler on {@code routes} — Javalin 7's routing surface, {@code
     * JavalinConfig.routes} (a {@link JavalinDefaultRoutingApi}), reached from inside {@code
     * Javalin.create(config -> ...)} rather than chained off the {@code Javalin} instance itself
     * (a routing-API change from the 5.x/6.x line this codebase was originally drafted against).
     */
    public void register(JavalinDefaultRoutingApi routes) {
        routes.post("/api/commands", this::handle);
    }

    private void handle(Context ctx) {
        GameHostRegistry.Session session = registry.current();
        PlayerId seat = BearerAuth.requireSeat(ctx, session.seats());
        Command command = CommandCodec.decode(ctx.body());
        PlayerId actor = CommandActor.actorOf(command);
        if (!actor.equals(seat)) {
            throw new ForbiddenException(
                    "seat token authorizes \"" + seat.leader() + "\" to act, not \"" + actor.leader() + "\"");
        }
        switch (session.host().submit(seat, command)) {
            case GameHost.Accepted accepted -> ctx.status(200).json(acceptedBody(accepted));
            case GameHost.Refused refused -> ctx.status(422).json(OutboundJson.rejectionEnvelope(refused.rejection()));
        }
    }

    private static ObjectNode acceptedBody(GameHost.Accepted accepted) {
        ObjectNode body = OutboundJson.mapper().createObjectNode();
        body.put("apiVersion", OutboundJson.API_VERSION);
        ArrayNode events = body.putArray("events");
        List<RedactedEvent> callerEvents = accepted.callerEvents();
        long seq = accepted.firstSeq();
        for (RedactedEvent event : callerEvents) {
            ObjectNode entry = OutboundJson.mapper().createObjectNode();
            entry.put("seq", seq++);
            entry.set("event", OutboundJson.encode(event));
            events.add(entry);
        }
        return body;
    }
}
