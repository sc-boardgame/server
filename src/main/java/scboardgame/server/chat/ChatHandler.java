package scboardgame.server.chat;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import engine.state.PlayerId;
import io.javalin.http.Context;
import io.javalin.router.JavalinDefaultRoutingApi;
import scboardgame.server.auth.Seats;
import scboardgame.server.codec.DecodeError;
import scboardgame.server.codec.OutboundJson;
import scboardgame.server.http.BearerAuth;

/**
 * {@code POST /api/chat} says something as the seat of the token, {@code GET /api/chat?after=<id>}
 * reads what was said. New messages also arrive on {@code /api/events} as {@code event: chat}.
 */
public final class ChatHandler {

    private final ChatRoom room;
    private final Seats seats;

    public ChatHandler(ChatRoom room, Seats seats) {
        this.room = room;
        this.seats = seats;
    }

    public void register(JavalinDefaultRoutingApi routes) {
        routes.get("/api/chat", this::read);
        routes.post("/api/chat", this::say);
        routes.exception(ChatRefusedException.class, ChatHandler::refuse);
    }

    private void read(Context ctx) {
        BearerAuth.requireSeat(ctx, seats);
        long after;
        try {
            String given = ctx.queryParam("after");
            after = given == null ? 0 : Long.parseLong(given);
        } catch (NumberFormatException e) {
            throw new DecodeError("after is not a message id");
        }
        ObjectNode body = OutboundJson.mapper().createObjectNode();
        body.put("apiVersion", OutboundJson.API_VERSION);
        ArrayNode messages = body.putArray("messages");
        room.after(after).forEach(message -> messages.add(encode(message)));
        ctx.json(body);
    }

    private void say(Context ctx) {
        PlayerId seat = BearerAuth.requireSeat(ctx, seats);
        JsonNode body;
        try {
            body = OutboundJson.mapper().readTree(ctx.body());
        } catch (JsonProcessingException e) {
            throw new DecodeError("the body is not JSON: " + e.getOriginalMessage());
        }
        if (body == null || !body.path("text").isTextual()) {
            throw new DecodeError("text is missing");
        }
        ctx.json(envelope(room.say(seat, body.path("ai").asBoolean(false), body.get("text").textValue())));
    }

    private static void refuse(ChatRefusedException e, Context ctx) {
        ObjectNode body = OutboundJson.mapper().createObjectNode();
        body.put("apiVersion", OutboundJson.API_VERSION);
        body.put("error", e.getMessage());
        if (e.tooFast()) {
            ctx.header("Retry-After", String.valueOf(ChatRoom.WINDOW.toSeconds()));
        }
        ctx.status(e.tooFast() ? 429 : 400).json(body);
    }

    /** One message as {@code POST /api/chat} answers it and the event stream carries it. */
    public static ObjectNode envelope(ChatMessage message) {
        ObjectNode body = OutboundJson.mapper().createObjectNode();
        body.put("apiVersion", OutboundJson.API_VERSION);
        body.set("message", encode(message));
        return body;
    }

    private static ObjectNode encode(ChatMessage message) {
        ObjectNode node = OutboundJson.mapper().createObjectNode();
        node.put("id", message.id());
        node.put("from", message.from().leader());
        node.put("ai", message.ai());
        node.put("at", message.at().toString());
        node.put("text", message.text());
        return node;
    }
}
