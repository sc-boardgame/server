package scboardgame.server.http;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import engine.command.Command;
import engine.state.PlayerId;
import io.javalin.http.Context;
import io.javalin.router.JavalinDefaultRoutingApi;
import java.util.List;
import java.util.Optional;
import scboardgame.server.clock.GameClocks;
import scboardgame.server.codec.CatalogJson;
import scboardgame.server.codec.CommandCodec;
import scboardgame.server.codec.OutboundJson;
import scboardgame.server.host.GameHost;
import scboardgame.server.host.GameHostRegistry;
import scboardgame.server.host.GameStatus;

/**
 * The read-only endpoints (architecture.md §8): {@code legal-commands}/{@code status}/{@code
 * catalog}/{@code meta}/{@code health}. All lock-free — none of these ever touch {@code
 * GameHost}'s single writer thread; {@link GameHost#legalCommands}/{@link GameHost#status} are
 * the lock-free reads S1 built.
 *
 * <p>The viewpoint for {@code legal-commands} is always the seat resolved from the bearer token
 * (architecture.md §6), never a spoofable query parameter. {@code status}/{@code catalog}/{@code
 * meta}/{@code health} carry no viewpoint at all (they're either derived facts safe for any seat,
 * or static/non-secret metadata) and so require no token.
 *
 * <p><b>S6:</b> {@code legal-commands}/{@code status}/{@code meta} resolve the live {@link
 * GameHostRegistry.Session} fresh on every request, so a {@code POST /admin/bootstrap} swap is
 * visible to the very next read (same reasoning as {@link CommandHandler}). {@code catalog} stays
 * cached from whichever {@code Catalog} the registry's session held at construction time — the
 * catalog is fixed for the whole process regardless of which game is currently live (S6's {@code
 * bootstrap.AdminHandlers} always provisions against the one shared {@code Catalog}, never a
 * different one), so there is nothing to re-read per request there.
 */
public final class ReadHandlers {

    private final GameHostRegistry registry;
    private final GameClocks clocks;
    private final String catalogJson;

    public ReadHandlers(GameHostRegistry registry, GameClocks clocks) {
        this.registry = registry;
        this.clocks = clocks;
        // The catalog is fixed for the process's life (immutable/cacheable, architecture.md §8) —
        // computed once here rather than re-exported on every request.
        this.catalogJson = CatalogJson.toJson(registry.current().host().catalog());
    }

    /** Registers all five read endpoints on {@code routes} (see {@link CommandHandler#register} for why). */
    public void register(JavalinDefaultRoutingApi routes) {
        routes.get("/api/legal-commands", this::legalCommands);
        routes.get("/api/status", this::status);
        routes.get("/api/catalog", this::catalog);
        routes.get("/api/meta", this::meta);
        routes.get("/api/health", this::health);
    }

    /**
     * {@code {"apiVersion":1,"commands":[<bare @type-tagged Command JSON>, ...]}} — a straight
     * passthrough of {@code Engine.legalCommands} for the seat resolved from the token (401 if
     * missing/invalid). M4.5 caveat (architecture.md §8): one canonical payment per candidate for
     * any purchase/build command, not the full payment space. Empty for a seat whose commands are
     * refused anyway, such as one that forfeited.
     */
    private void legalCommands(Context ctx) {
        GameHostRegistry.Session session = registry.current();
        PlayerId seat = BearerAuth.requireSeat(ctx, session.seats());
        List<Command> commands = clocks.refusal(seat).isPresent() ? List.of() : session.host().legalCommands(seat);
        ObjectNode body = OutboundJson.mapper().createObjectNode();
        body.put("apiVersion", OutboundJson.API_VERSION);
        ArrayNode array = body.putArray("commands");
        for (Command command : commands) {
            array.add(CommandCodec.encode(command));
        }
        ctx.json(body);
    }

    /**
     * {@code {"apiVersion":1,"round":<int>,"phase":"<SETUP|PLANNING|EXECUTION|REGROUPING|
     * GAME_OVER>","currentPlayer":<leader-string-or-null>}} — public, no viewpoint, derived purely
     * from {@code flow.stack()} (architecture.md §8). A game whose time is up is over too. {@code
     * ai} lists the seats an AI plays, {@code aiWanted} those the players voted to give to one, {@code
     * forfeited} those that gave up.
     */
    private void status(Context ctx) {
        GameHost host = registry.current().host();
        GameStatus status = host.status();
        ObjectNode body = OutboundJson.mapper().createObjectNode();
        body.put("apiVersion", OutboundJson.API_VERSION);
        body.put("round", status.round());
        boolean timeUp = clocks.timeUp();
        body.put("phase", (timeUp ? GameStatus.Phase.GAME_OVER : status.phase()).name());
        body.put("timeUp", timeUp);
        ArrayNode ais = body.putArray("ai");
        clocks.ais().forEach(player -> ais.add(player.leader()));
        ArrayNode aiWanted = body.putArray("aiWanted");
        clocks.aiWanted().keySet().forEach(player -> aiWanted.add(player.leader()));
        ArrayNode forfeited = body.putArray("forfeited");
        host.currentState().forfeited().forEach(player -> forfeited.add(player.leader()));
        Optional<PlayerId> currentPlayer = timeUp ? Optional.empty() : status.currentPlayer();
        if (currentPlayer.isPresent()) {
            body.put("currentPlayer", currentPlayer.get().leader());
        } else {
            body.putNull("currentPlayer");
        }
        ctx.json(body);
    }

    /** The engine's own catalog dump, byte-for-byte ({@code CatalogExporter.toJson}); immutable/cacheable. */
    private void catalog(Context ctx) {
        ctx.contentType("application/json").result(catalogJson);
    }

    /**
     * {@code {"apiVersion":1,"gameId":"<uuid>","players":["<leader>", ...],"ruleset":{...}}} —
     * non-secret metadata; deliberately never includes a token (that would defeat the whole point
     * of {@code Seats} — see architecture.md §8's "non-secret" note). {@code ruleset} is the fixed
     * table configuration handed in at bootstrap (Brood War toggle + active variants) — never
     * changes once the game starts, so it's read from the live {@link GameHostRegistry.Session}
     * rather than cached at construction (S6: a {@code POST /admin/bootstrap} swap changes it).
     */
    private void meta(Context ctx) {
        GameHostRegistry.Session session = registry.current();
        ObjectNode body = OutboundJson.mapper().createObjectNode();
        body.put("apiVersion", OutboundJson.API_VERSION);
        body.put("gameId", session.gameId());
        ArrayNode playerArray = body.putArray("players");
        for (PlayerId player : session.players()) {
            playerArray.add(player.leader());
        }
        body.set("ruleset", OutboundJson.encode(session.ruleset()));
        ctx.json(body);
    }

    /** Trivial liveness/readiness (architecture.md §8) — always 200 if the process is up. */
    private void health(Context ctx) {
        ObjectNode body = OutboundJson.mapper().createObjectNode();
        body.put("apiVersion", OutboundJson.API_VERSION);
        body.put("status", "ok");
        ctx.status(200).json(body);
    }
}
