package scboardgame.server.clock;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import engine.state.PlayerId;
import io.javalin.http.Context;
import io.javalin.router.JavalinDefaultRoutingApi;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import scboardgame.server.auth.Seats;
import scboardgame.server.bootstrap.AdminAuth;
import scboardgame.server.codec.DecodeError;
import scboardgame.server.codec.OutboundJson;
import scboardgame.server.host.Activity;
import scboardgame.server.http.BearerAuth;

/**
 * {@code GET /api/clocks} reads the clocks, {@code POST /api/clocks/back} says that the player is
 * there, {@code POST /api/clocks/vote} votes on a seat whose player isn't. With {@code POST
 * /api/clocks/forfeit} an AI asks to give up, and {@code POST /api/clocks/forfeit/vote} answers it. Changes also arrive on
 * {@code /api/events} as {@code event: clocks}. {@code GET /admin/seats} tells the manager which seats
 * need an AI, and whose API key was offered for it, and whom the game waits for.
 */
public final class ClockHandler {

    /** A provider's name, never a key: whatever else is sent here is refused. */
    private static final Pattern PROVIDER = Pattern.compile("[a-z][a-z0-9-]{0,31}");

    private final GameClocks clocks;
    private final Seats seats;
    private final AdminAuth admin;
    private final Activity activity;

    public ClockHandler(GameClocks clocks, Seats seats, AdminAuth admin, Activity activity) {
        this.clocks = clocks;
        this.seats = seats;
        this.admin = admin;
        this.activity = activity;
    }

    public void register(JavalinDefaultRoutingApi routes) {
        routes.get("/api/clocks", this::read);
        routes.post("/api/clocks/back", this::back);
        routes.post("/api/clocks/vote", this::vote);
        routes.post("/api/clocks/forfeit", this::askToForfeit);
        routes.post("/api/clocks/forfeit/vote", this::answerForfeit);
        routes.get("/admin/seats", this::wanted);
    }

    private void read(Context ctx) {
        BearerAuth.requireSeat(ctx, seats);
        ctx.json(envelope(clocks.snapshot()));
    }

    private void back(Context ctx) {
        clocks.present(BearerAuth.requireSeat(ctx, seats));
        ctx.json(envelope(clocks.snapshot()));
    }

    private void vote(Context ctx) {
        PlayerId seat = BearerAuth.requireSeat(ctx, seats);
        JsonNode body = body(ctx);
        GameClocks.Choice choice = switch (body.path("choice").asText()) {
            case "AI" -> GameClocks.Choice.AI;
            case "REMOVE" -> GameClocks.Choice.REMOVE;
            default -> throw new DecodeError("choice must be AI or REMOVE");
        };
        JsonNode key = body.path("key");
        if (!key.isMissingNode() && !key.isNull() && !(key.isTextual() && PROVIDER.matcher(key.textValue()).matches())) {
            throw new DecodeError("key must be the name of a provider");
        }
        answer(ctx, clocks.vote(seat, choice, Optional.ofNullable(key.textValue())), "there is no vote for this seat");
    }

    private void askToForfeit(Context ctx) {
        answer(ctx, clocks.askToForfeit(BearerAuth.requireSeat(ctx, seats)), "this seat can't ask to give up now");
    }

    private void answerForfeit(Context ctx) {
        PlayerId seat = BearerAuth.requireSeat(ctx, seats);
        JsonNode body = body(ctx);
        JsonNode player = body.path("player");
        JsonNode accept = body.path("accept");
        if (!player.isTextual() || !accept.isBoolean()) {
            throw new DecodeError("player must be a seat and accept true or false");
        }
        answer(ctx, clocks.answerForfeit(seat, new PlayerId(player.textValue()), accept.booleanValue()), "that seat doesn't ask this one");
    }

    private static JsonNode body(Context ctx) {
        try {
            return OutboundJson.mapper().readTree(ctx.body());
        } catch (JsonProcessingException e) {
            throw new DecodeError("the body is not JSON: " + e.getOriginalMessage());
        }
    }

    private void answer(Context ctx, boolean done, String otherwise) {
        if (done) {
            ctx.json(envelope(clocks.snapshot()));
        } else {
            ObjectNode refused = OutboundJson.mapper().createObjectNode();
            refused.put("apiVersion", OutboundJson.API_VERSION);
            refused.put("error", otherwise);
            ctx.status(409).json(refused);
        }
    }

    private void wanted(Context ctx) {
        admin.require(ctx);
        ObjectNode body = OutboundJson.mapper().createObjectNode();
        body.put("apiVersion", OutboundJson.API_VERSION);
        ArrayNode wanted = body.putArray("aiWanted");
        clocks.aiWanted().forEach((player, offer) -> {
            ObjectNode seat = wanted.addObject();
            seat.put("player", player.leader());
            if (offer.isPresent()) {
                seat.putObject("offer").put("from", offer.get().from().leader()).put("provider", offer.get().provider());
            } else {
                seat.putNull("offer");
            }
        });
        // Not in the public status: that a seat can react to somebody's move gives away a card in its hand.
        ArrayNode waitingFor = body.putArray("waitingFor");
        clocks.waitingFor().forEach((player, turn) -> {
            ObjectNode seat = waitingFor.addObject().put("player", player.leader());
            if (turn.isPresent()) {
                seat.put("turn", turn.getAsLong());
            } else {
                seat.putNull("turn");
            }
        });
        activity.idleSince().ifPresentOrElse(since -> body.put("idleSince", since.toString()), () -> body.putNull("idleSince"));
        ctx.json(body);
    }

    /** The clocks as {@code GET /api/clocks} answers them and the event stream carries them. */
    public static ObjectNode envelope(ClockSnapshot snapshot) {
        ObjectNode body = OutboundJson.mapper().createObjectNode();
        body.put("apiVersion", OutboundJson.API_VERSION);
        ObjectNode clocks = body.putObject("clocks");
        millis(clocks, "gameLeftMs", snapshot.gameLeft());
        clocks.put("timeUp", snapshot.timeUp());
        if (snapshot.timer().isPresent()) {
            TurnTimer timer = snapshot.timer().get();
            clocks.putObject("turn").put("seconds", timer.limit().toSeconds()).put("maxExtensions", timer.max())
                    .put("everyTurns", timer.everyTurns()).put("started", snapshot.started());
        } else {
            clocks.putNull("turn");
        }
        ArrayNode seats = clocks.putArray("seats");
        for (ClockSnapshot.Seat seat : snapshot.seats()) {
            ObjectNode node = seats.addObject();
            node.put("player", seat.player().leader());
            node.put("by", seat.by().name());
            millis(node, "leftMs", seat.left());
            node.put("limitMs", seat.limit().toMillis());
            node.put("extensions", seat.extensions());
            node.put("random", seat.random());
            node.put("strikes", seat.strikes());
        }
        if (snapshot.vote().isPresent()) {
            ClockSnapshot.Vote vote = snapshot.vote().get();
            ObjectNode node = clocks.putObject("vote");
            node.put("player", vote.about().leader());
            node.put("leftMs", vote.left().toMillis());
            leaders(node.putArray("voters"), vote.voters());
            leaders(node.putArray("voted"), vote.voted());
        } else {
            clocks.putNull("vote");
        }
        ArrayNode offers = clocks.putArray("forfeitOffers");
        for (ClockSnapshot.ForfeitOffer offer : snapshot.forfeitOffers()) {
            ObjectNode node = offers.addObject();
            node.put("player", offer.ai().leader());
            leaders(node.putArray("voters"), offer.voters());
            leaders(node.putArray("voted"), offer.voted());
        }
        return body;
    }

    private static void millis(ObjectNode node, String field, Optional<Duration> duration) {
        if (duration.isPresent()) {
            node.put(field, duration.get().toMillis());
        } else {
            node.putNull(field);
        }
    }

    private static void leaders(ArrayNode array, List<PlayerId> players) {
        players.forEach(player -> array.add(player.leader()));
    }
}
