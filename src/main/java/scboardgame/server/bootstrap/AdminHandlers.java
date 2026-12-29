package scboardgame.server.bootstrap;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import engine.Engine;
import engine.EngineImpl;
import engine.catalog.Catalog;
import engine.command.Command;
import engine.query.VariantQuery;
import engine.state.GameState;
import engine.state.PlayerId;
import engine.state.Ruleset;
import io.javalin.http.Context;
import io.javalin.router.JavalinDefaultRoutingApi;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.pcollections.TreePVector;
import scboardgame.server.auth.InMemorySeats;
import scboardgame.server.auth.Seats;
import scboardgame.server.codec.DecodeError;
import scboardgame.server.codec.OutboundJson;
import scboardgame.server.codec.RulesetCodec;
import scboardgame.server.host.DurableJournal;
import scboardgame.server.host.GameHost;
import scboardgame.server.host.GameHostRegistry;
import scboardgame.server.host.GameSnapshot;
import scboardgame.server.host.InMemoryJournal;
import scboardgame.server.host.Journal;

/**
 * The admin/ops endpoints (S6, architecture.md §8): {@code POST /admin/bootstrap} — the manager
 * seam — and {@code POST /admin/snapshot} — the ops convenience. Both are gated behind a single
 * static admin token, deliberately distinct from a {@code Seats} bearer token (architecture.md §6's
 * seat auth authorizes acting-as/observing-as a player, nothing administrative). A future manager
 * hardening this would swap the token check for whatever real auth it needs — the two handler
 * bodies below don't care, the same way {@code auth.Seats} being an interface let S3 stay agnostic
 * to how a seat token is minted.
 *
 * <h2>{@code POST /admin/bootstrap}</h2>
 *
 * The common case — reused directly from {@link Bootstrap}'s seam: build a fresh {@code GameState}
 * via {@code GameState.newGame(players, ruleset, seed)} from a request body of exactly those three
 * things, mint one seat token per player, and swap the process's live game
 * ({@link GameHostRegistry#replace}) to it. Two optional variants select a different source
 * instead of {@code newGame} (both still only ever reached through the same registry swap):
 *
 * <ul>
 *   <li>{@code "journalFile"} alongside {@code players}/{@code ruleset}/{@code seed} — provision
 *       the same fresh game, but back it with a brand-new {@link DurableJournal} at that path
 *       instead of an in-memory one (persists every future command from the very first one);
 *   <li>{@code "resumeJournalFile"} (+ optional {@code "resumeSnapshotFile"}) instead of
 *       {@code players}/{@code ruleset}/{@code seed} — fold an <em>existing</em> durable journal
 *       (S6 Hazard A/B) rather than starting a new game; the header already carries its own
 *       {@code {players, ruleset, seed}}, so none of those three fields is given directly.
 * </ul>
 *
 * <p>Deliberately absent, per the phase brief: any path that loads a bare serialized {@code
 * GameState} with no backing journal at all — Hazard B's "the journal is truth, a snapshot never
 * stands alone" holds for bootstrap too, not just for a running server's restart.
 *
 * <h2>{@code POST /admin/snapshot}</h2>
 *
 * Forces a {@link GameSnapshot} of the live session's current {@code GameState} + its watermark to
 * the file named in the request body — a pure fold-shortcut cache (architecture.md §7), never
 * something a future load is required to use.
 *
 * <h2>{@code PUT /admin/seats/{player}/token}</h2>
 *
 * Gives a seat the token in the body ({@code {"token":"...", "ai":false}}) and closes the seat's open
 * event streams, so that whoever held it before is out. {@code ai} says whether an AI plays it from now
 * on, which with {@code Variant.AI_FACTIONS_LAST} also decides when the seat chooses its faction. The caller must put the same token wherever this
 * container reads {@code SCBG_SEAT_TOKENS} from, or a restart brings the old one back.
 */
public final class AdminHandlers {

    public static final String BOOTSTRAP_PATH = "/admin/bootstrap";
    public static final String SNAPSHOT_PATH = "/admin/snapshot";
    public static final String SEAT_TOKEN_PATH = "/admin/seats/{player}/token";

    /** The admin token header (architecture.md §6's seat-token header is reserved for {@code Authorization}). */
    public static final String ADMIN_TOKEN_HEADER = AdminAuth.HEADER;

    private final GameHostRegistry registry;
    private final Catalog catalog;
    private final AdminAuth auth;
    private final Consumer<PlayerId> disconnect;

    /** What a manager mints, and nothing that {@code SCBG_SEAT_TOKENS} could not carry. */
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{32,512}={0,2}");

    /** @param disconnect closes the open event streams of a seat */
    public AdminHandlers(GameHostRegistry registry, Catalog catalog, AdminAuth auth, Consumer<PlayerId> disconnect) {
        this.registry = registry;
        this.catalog = catalog;
        this.auth = auth;
        this.disconnect = disconnect;
    }

    /**
     * Registers both admin endpoints, plus the {@link AdminAuth} refusal →
     * 401 mapping, on {@code routes} (see {@code http.CommandHandler#register} for why this
     * per-app-config registration shape). A dedicated exception type rather than reusing {@code
     * http.UnauthorizedException}: that one is package-private to {@code http} (S3's seat-token
     * gate is not a seam {@code bootstrap} is meant to reach into), and the admin gate is a
     * genuinely distinct concern (architecture.md §6) — a different token, a different header, a
     * different audience — so it earns its own exception type rather than a cross-package reach.
     */
    public void register(JavalinDefaultRoutingApi routes) {
        routes.post(BOOTSTRAP_PATH, this::bootstrap);
        routes.post(SNAPSHOT_PATH, this::snapshot);
        routes.put(SEAT_TOKEN_PATH, this::replaceSeatToken);
        routes.exception(AdminAuth.AdminUnauthorizedException.class, (e, ctx) -> {
            ObjectNode body = OutboundJson.mapper().createObjectNode();
            body.put("apiVersion", OutboundJson.API_VERSION);
            body.put("error", e.getMessage());
            ctx.status(401).json(body);
        });
    }

    private void bootstrap(Context ctx) {
        auth.require(ctx);
        JsonNode body = parseBody(ctx.body());

        GameHostRegistry.Session session = body.has("resumeJournalFile")
                ? resumeFromJournal(body)
                : provisionFresh(body);

        registry.replace(session);
        ctx.status(200).json(bootstrapResponse(session));
    }

    private void snapshot(Context ctx) {
        auth.require(ctx);
        JsonNode body = parseBody(ctx.body());
        JsonNode fileNode = body.get("file");
        if (fileNode == null || !fileNode.isTextual() || fileNode.textValue().isBlank()) {
            throw new DecodeError("snapshot request must carry a non-empty string \"file\"");
        }
        Path file = Path.of(fileNode.textValue());

        GameHostRegistry.Session session = registry.current();
        long watermark = session.host().watermark();
        GameState state = session.host().currentState();
        GameSnapshot.writeTo(file, new GameSnapshot(watermark, state));

        ObjectNode response = OutboundJson.mapper().createObjectNode();
        response.put("apiVersion", OutboundJson.API_VERSION);
        response.put("watermark", watermark);
        response.put("file", file.toString());
        ctx.status(200).json(response);
    }

    private void replaceSeatToken(Context ctx) {
        auth.require(ctx);
        JsonNode body = parseBody(ctx.body());
        JsonNode token = body.path("token");
        JsonNode ai = body.path("ai");
        if (!ai.isMissingNode() && !ai.isBoolean()) {
            throw new DecodeError("\"ai\" must be true or false");
        }
        if (!token.isTextual() || !TOKEN.matcher(token.textValue()).matches()) {
            throw new DecodeError("\"token\" must be 32 to 512 characters of URL-safe base64");
        }
        PlayerId player = new PlayerId(ctx.pathParam("player"));
        GameHostRegistry.Session session = registry.current();
        Seats seats = session.seats();
        if (!seats.tokensByPlayer().containsKey(player)) {
            throw new DecodeError("there is no seat \"" + player.leader() + "\"");
        }
        try {
            seats.replaceToken(player, token.textValue());
        } catch (IllegalArgumentException e) {
            throw new DecodeError(e.getMessage());
        }
        seats.setAi(player, ai.asBoolean(false));
        if (VariantQuery.letsAisChooseFactionsLast(session.host().currentState())) {
            // Refused where it changes nothing, such as once the seat has its faction.
            session.host().submit(player, new Command.MoveFactionChoice(player, seats.isAi(player)));
        }
        disconnect.accept(player);
        ctx.status(204);
    }

    // -- bootstrap sources --

    /** The common case: {@code {players, ruleset, seed}} → {@code GameState.newGame} (reusing {@link Bootstrap}'s seam). */
    private GameHostRegistry.Session provisionFresh(JsonNode body) {
        List<PlayerId> players = decodePlayers(body);
        Ruleset ruleset = RulesetCodec.decode(body.get("ruleset"));
        ruleset.violation(players.size()).ifPresent(violation -> {
            throw new DecodeError("ruleset: " + violation.reason() + " (" + violation.rule() + ")");
        });
        JsonNode seedNode = body.get("seed");
        if (seedNode == null || !seedNode.isIntegralNumber()) {
            throw new DecodeError("bootstrap request must carry an integer \"seed\"");
        }
        long seed = seedNode.asLong();

        Journal.Seed journalSeed = new Journal.Seed(TreePVector.from(players), ruleset, seed);
        GameState state = GameState.newGame(journalSeed.players(), journalSeed.ruleset(), journalSeed.seed());

        Journal journal;
        JsonNode journalFileNode = body.get("journalFile");
        if (journalFileNode != null && journalFileNode.isTextual() && !journalFileNode.textValue().isBlank()) {
            journal = DurableJournal.create(Path.of(journalFileNode.textValue()), journalSeed);
        } else {
            journal = new InMemoryJournal(journalSeed);
        }

        GameHost host = new GameHost(catalog, state, journal);
        Seats seats = InMemorySeats.mint(players);
        return new GameHostRegistry.Session(host, seats, players, ruleset, newGameId());
    }

    /** The resume-a-saved-journal variant (Hazard A/B): fold an existing durable journal file, optionally with a snapshot shortcut. */
    private GameHostRegistry.Session resumeFromJournal(JsonNode body) {
        String journalFile = requireText(body, "resumeJournalFile");
        Optional<GameSnapshot> snapshot = Optional.empty();
        JsonNode snapshotFileNode = body.get("resumeSnapshotFile");
        if (snapshotFileNode != null && snapshotFileNode.isTextual() && !snapshotFileNode.textValue().isBlank()) {
            snapshot = GameSnapshot.readIfPresent(Path.of(snapshotFileNode.textValue()));
        }

        Engine engine = new EngineImpl(catalog);
        DurableJournal.Loaded loaded = DurableJournal.load(Path.of(journalFile), snapshot, engine);
        GameHost host = new GameHost(catalog, engine, loaded.current(), loaded.journal());

        List<PlayerId> players = new ArrayList<>(loaded.journal().seed().players());
        Ruleset ruleset = loaded.journal().seed().ruleset();
        Seats seats = InMemorySeats.mint(players);
        return new GameHostRegistry.Session(host, seats, players, ruleset, newGameId());
    }

    private static List<PlayerId> decodePlayers(JsonNode body) {
        JsonNode playersNode = body.get("players");
        if (playersNode == null || !playersNode.isArray() || playersNode.isEmpty()) {
            throw new DecodeError("bootstrap request must carry a non-empty array \"players\"");
        }
        List<PlayerId> players = new ArrayList<>();
        for (JsonNode playerNode : playersNode) {
            if (!playerNode.isTextual()) {
                throw new DecodeError("each entry of \"players\" must be a string");
            }
            players.add(new PlayerId(playerNode.textValue()));
        }
        return players;
    }

    private static String requireText(JsonNode body, String field) {
        JsonNode node = body.get(field);
        if (node == null || !node.isTextual() || node.textValue().isBlank()) {
            throw new DecodeError("bootstrap request must carry a non-empty string \"" + field + "\"");
        }
        return node.textValue();
    }

    private static ObjectNode bootstrapResponse(GameHostRegistry.Session session) {
        ObjectNode body = OutboundJson.mapper().createObjectNode();
        body.put("apiVersion", OutboundJson.API_VERSION);
        body.put("gameId", session.gameId());
        ArrayNode playerArray = body.putArray("players");
        for (PlayerId player : session.players()) {
            playerArray.add(player.leader());
        }
        ArrayNode seatArray = body.putArray("seats");
        session.seats().tokensByPlayer().forEach((player, token) -> {
            ObjectNode seat = OutboundJson.mapper().createObjectNode();
            seat.put("player", player.leader());
            seat.put("token", token);
            seatArray.add(seat);
        });
        return body;
    }

    private static String newGameId() {
        return UUID.randomUUID().toString();
    }

    private static JsonNode parseBody(String body) {
        try {
            JsonNode node = OutboundJson.mapper().readTree(body);
            if (node == null || !node.isObject()) {
                throw new DecodeError("request body must be a JSON object");
            }
            return node;
        } catch (JsonProcessingException e) {
            throw new DecodeError("not well-formed JSON", e);
        }
    }
}
