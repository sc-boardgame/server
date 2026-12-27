package scboardgame.server.replay;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import engine.Engine;
import engine.ReduceResult;
import engine.event.Event;
import engine.state.GameState;
import engine.state.PlayerId;
import engine.view.EventRedactor;
import java.io.IOException;
import java.io.OutputStream;
import java.util.List;
import scboardgame.server.auth.CommandActor;
import scboardgame.server.codec.OutboundJson;
import scboardgame.server.host.Journal;

/**
 * A game from its first command to its last, as one seat saw it: the seat's redacted view after
 * every command, and the redacted events that led there. Nothing the seat could not see at the time
 * is in it, so it may be handed to that seat's player.
 *
 * <pre>
 * {"format": 1, "apiVersion": 1, "player": "player1",
 *  "start": &lt;PlayerView&gt;,
 *  "steps": [{"seq": 3, "actor": "player2", "events": [&lt;RedactedEvent&gt;, ...], "delta": &lt;JsonDelta&gt;}, ...]}
 * </pre>
 *
 * {@code seq} is the last event's, as in {@code GET /api/view}. {@code delta} is {@code null} when
 * the seat saw no change.
 */
final class Recording {

    /** Raised when a reader of the old shape could not read the new one. */
    static final int FORMAT = 1;

    private Recording() {
    }

    static void write(Engine engine, Journal.Seed seed, List<Journal.Entry> entries, PlayerId seat,
                      OutputStream out) throws IOException {
        GameState state = GameState.newGame(seed.players(), seed.ruleset(), seed.seed());
        JsonNode view = OutboundJson.encode(engine.viewFor(state, engine.actingAs(state, seat)));

        try (JsonGenerator json = OutboundJson.mapper().createGenerator(out)) {
            json.writeStartObject();
            json.writeNumberField("format", FORMAT);
            json.writeNumberField("apiVersion", OutboundJson.API_VERSION);
            json.writeStringField("player", seat.leader());
            json.writePOJOField("start", view);
            json.writeArrayFieldStart("steps");
            for (Journal.Entry entry : entries) {
                if (!(engine.reduce(state, entry.command()) instanceof ReduceResult.Reduced reduced)) {
                    throw new IllegalStateException("the journal no longer replays at seq " + entry.firstSeq());
                }
                state = reduced.state();
                JsonNode next = OutboundJson.encode(engine.viewFor(state, engine.actingAs(state, seat)));
                json.writeStartObject();
                json.writeNumberField("seq", entry.firstSeq() + entry.events().size() - 1);
                json.writeStringField("actor", CommandActor.actorOf(entry.command()).leader());
                json.writePOJOField("events", redacted(entry.events(), seat));
                json.writePOJOField("delta", JsonDelta.between(view, next));
                json.writeEndObject();
                view = next;
            }
            json.writeEndArray();
            json.writeEndObject();
        }
    }

    private static ArrayNode redacted(List<Event> events, PlayerId seat) {
        ArrayNode array = OutboundJson.mapper().createArrayNode();
        for (Event event : events) {
            array.add(OutboundJson.encode(EventRedactor.redact(event, seat)));
        }
        return array;
    }
}
