package scboardgame.server.replay;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Reads a {@link JsonDelta} the way a client does. */
final class Deltas {

    private Deltas() {
    }

    static JsonNode apply(JsonNode before, JsonNode delta) {
        if (delta == null || delta.isNull()) {
            return before;
        }
        return switch (delta.get(0).asInt()) {
            case 0 -> delta.get(1);
            case 1 -> {
                ObjectNode result = ((ObjectNode) before).deepCopy();
                delta.get(1).properties().forEach(field ->
                        result.set(field.getKey(), apply(before.get(field.getKey()), field.getValue())));
                delta.path(2).forEach(name -> result.remove(name.asText()));
                yield result;
            }
            case 2 -> {
                ArrayNode result = JsonNodeFactory.instance.arrayNode();
                for (int i = 0; i < delta.get(1).asInt(); i++) {
                    JsonNode old = before.has(i) ? before.get(i) : NullNode.instance;
                    result.add(apply(old, delta.get(2).get(Integer.toString(i))));
                }
                yield result;
            }
            default -> throw new AssertionError("no such delta: " + delta);
        };
    }
}
