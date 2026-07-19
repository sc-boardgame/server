package scboardgame.server.http;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import engine.command.Command;
import engine.state.PlayerId;
import engine.state.Ruleset;
import io.javalin.http.Context;
import io.javalin.router.JavalinDefaultRoutingApi;
import java.util.List;
import java.util.Optional;
import scboardgame.server.auth.Seats;
import scboardgame.server.codec.CatalogJson;
import scboardgame.server.codec.CommandCodec;
import scboardgame.server.codec.OutboundJson;
import scboardgame.server.host.GameHost;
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
 */
public final class ReadHandlers {

    private final GameHost host;
    private final Seats seats;
    private final List<PlayerId> players;
    private final String gameId;
    private final Ruleset ruleset;
    private final String catalogJson;

    public ReadHandlers(GameHost host, Seats seats, List<PlayerId> players, String gameId, Ruleset ruleset) {
        this.host = host;
        this.seats = seats;
        this.players = players;
        this.gameId = gameId;
        this.ruleset = ruleset;
        // The catalog is fixed for the process's life (immutable/cacheable, architecture.md §8) —
        // computed once here rather than re-exported on every request.
        this.catalogJson = CatalogJson.toJson(host.catalog());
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
     * any purchase/build command, not the full payment space.
     */
    private void legalCommands(Context ctx) {
        PlayerId seat = BearerAuth.requireSeat(ctx, seats);
        List<Command> commands = host.legalCommands(seat);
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
     * from {@code flow.stack()} (architecture.md §8).
     */
    private void status(Context ctx) {
        GameStatus status = host.status();
        ObjectNode body = OutboundJson.mapper().createObjectNode();
        body.put("apiVersion", OutboundJson.API_VERSION);
        body.put("round", status.round());
        body.put("phase", status.phase().name());
        Optional<PlayerId> currentPlayer = status.currentPlayer();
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
     * of {@link Seats} — see architecture.md §8's "non-secret" note). {@code ruleset} is the fixed
     * table configuration handed in at bootstrap (Brood War toggle + active variants) — never
     * changes once the game starts, so it's carried here directly rather than read off {@code
     * GameHost}'s live state.
     */
    private void meta(Context ctx) {
        ObjectNode body = OutboundJson.mapper().createObjectNode();
        body.put("apiVersion", OutboundJson.API_VERSION);
        body.put("gameId", gameId);
        ArrayNode playerArray = body.putArray("players");
        for (PlayerId player : players) {
            playerArray.add(player.leader());
        }
        body.set("ruleset", OutboundJson.encode(ruleset));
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
