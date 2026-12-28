package scboardgame.server.http;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import engine.command.Command;
import engine.state.PlayerId;
import engine.view.RedactedEvent;
import io.javalin.http.Context;
import io.javalin.router.JavalinDefaultRoutingApi;
import java.util.List;
import java.util.Optional;
import scboardgame.server.auth.CommandActor;
import scboardgame.server.clock.GameClocks;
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
 *       equals the seat, or the player the seat decides for right now ({@link GameHost#actingAs};
 *       403 otherwise — impersonation guard, architecture.md §6; this is
 *       orthogonal to engine legality);
 *   <li>{@link GameHost#submit(PlayerId, Command)}: {@code Accepted} → 200 + the caller's own
 *       redacted events, each tagged with its {@code seq}; {@code Refused} → 422 + {@link
 *       OutboundJson#rejectionEnvelope} (carries the governing {@code RuleId}); {@code Unavailable}
 *       → 503 + {@code Retry-After}, or 409 when fenced (persistence P2 — see
 *       {@link #respondUnavailable}).
 * </ol>
 *
 * <p><b>Response shape (200):</b> {@code {"apiVersion":1,"events":[{"seq":<long>,"event":<kind-
 * tagged RedactedEvent>}, ...]}} — a flat envelope with one {@code apiVersion} at the top, not a
 * nested {@code eventEnvelope} per entry (that shape is reserved for the S4 SSE stream, where each
 * delivery travels alone and needs its own envelope).
 *
 * <p><b>409 vs 422 vs 503.</b> An engine rule refusal is always 422 Unprocessable Entity, per the
 * phase doc's recommendation. 409 — reserved through S6 for "a genuine future state-conflict" — is
 * now spent on exactly that: persistence P2's fencing failure, where another container has taken
 * ownership of this game and no retry against this process can ever succeed. 503 is the transient
 * durability failure. All three must stay clearly distinct: telling a client its legal move was
 * illegal (422) when the real problem was the database is actively misleading, and telling it to
 * retry (503) when it has been fenced is an infinite loop. 409 also answers a command after the game's
 * time is up, from a seat the others voted out and the like ({@link GameClocks#refusal}).
 *
 * <p><b>S6:</b> resolves the live {@code (GameHost, Seats)} pair from {@link GameHostRegistry}
 * fresh on every request (one {@link GameHostRegistry#current()} read per request, so a request is
 * never torn between an old and a new session) rather than capturing them at construction — the
 * seam that lets {@code POST /admin/bootstrap} replace the live game and have the very next
 * command land against it, with no server restart.
 */
public final class CommandHandler {

    /**
     * The {@code Retry-After} hint on a 503. Short on purpose: the failure modes this covers are a
     * lost connection or a failover, both of which typically clear in well under a second, and the
     * game is turn-based — a client waiting 2 s to re-send is imperceptible to a human player.
     */
    private static final int RETRY_AFTER_SECONDS = 2;

    private final GameHostRegistry registry;
    private final GameClocks clocks;

    public CommandHandler(GameHostRegistry registry, GameClocks clocks) {
        this.registry = registry;
        this.clocks = clocks;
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
        if (!actor.equals(seat) && !actor.equals(session.host().actingAs(seat))) {
            throw new ForbiddenException(
                    "seat token authorizes \"" + seat.leader() + "\" to act, not \"" + actor.leader() + "\"");
        }
        Optional<String> refusal = clocks.refusal(seat, command);
        if (refusal.isPresent()) {
            respondNotTaken(ctx, 409, refusal.get(), false);
            return;
        }
        switch (session.host().submit(seat, command)) {
            case GameHost.Accepted accepted -> {
                clocks.present(seat);
                ctx.status(200).json(acceptedBody(accepted));
            }
            case GameHost.Refused refused -> ctx.status(422).json(OutboundJson.rejectionEnvelope(refused.rejection()));
            case GameHost.Unavailable unavailable -> respondUnavailable(ctx, unavailable);
        }
    }

    /**
     * The P2 durability-failure mapping (persistence/plan.md P2 task 7). Both statuses tell the
     * client the command was <em>not</em> applied and was never illegal — deliberately never 422,
     * which would claim the engine rejected a perfectly legal move.
     *
     * <ul>
     *   <li><b>503 + {@code Retry-After}</b> for a transient failure: the journal could not reach
     *       its store this time. The identical command is safe to resend — {@code append} is
     *       idempotent and definitive, so nothing partial was left behind.
     *   <li><b>409</b> for {@code fenced}: another container has taken over this game. Retrying
     *       against <em>this</em> process will never succeed, so it must not look retryable; the
     *       client needs to be redirected to whoever now owns the game.
     * </ul>
     */
    private static void respondUnavailable(Context ctx, GameHost.Unavailable unavailable) {
        if (!unavailable.fenced()) {
            ctx.header("Retry-After", String.valueOf(RETRY_AFTER_SECONDS));
        }
        respondNotTaken(ctx, unavailable.fenced() ? 409 : 503, unavailable.reason(), !unavailable.fenced());
    }

    private static void respondNotTaken(Context ctx, int status, String reason, boolean retryable) {
        ObjectNode body = OutboundJson.mapper().createObjectNode();
        body.put("apiVersion", OutboundJson.API_VERSION);
        body.put("error", reason);
        body.put("retryable", retryable);
        ctx.status(status).json(body);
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
