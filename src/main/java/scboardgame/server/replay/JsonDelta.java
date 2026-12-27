package scboardgame.server.replay;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Iterator;
import java.util.Map;

/**
 * What changed between two JSON trees. A delta is one of
 *
 * <ul>
 *   <li>{@code [0, value]}: the whole value is new;
 *   <li>{@code [1, {field: delta}]} or {@code [1, {field: delta}, [removed fields]]}: an object;
 *   <li>{@code [2, length, {index: delta}]}: an array, cut or grown to {@code length}.
 * </ul>
 */
final class JsonDelta {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;
    private static final int REPLACE = 0;
    private static final int OBJECT = 1;
    private static final int ARRAY = 2;

    private JsonDelta() {
    }

    /** The delta from {@code before} to {@code after}, or {@code null} if they are equal. */
    static ArrayNode between(JsonNode before, JsonNode after) {
        if (before.equals(after)) {
            return null;
        }
        if (before instanceof ObjectNode from && after instanceof ObjectNode to) {
            return betweenObjects(from, to);
        }
        if (before instanceof ArrayNode from && after instanceof ArrayNode to) {
            return betweenArrays(from, to);
        }
        return replace(after);
    }

    private static ArrayNode replace(JsonNode value) {
        return NODES.arrayNode().add(REPLACE).add(value);
    }

    private static ArrayNode betweenObjects(ObjectNode before, ObjectNode after) {
        ObjectNode changes = NODES.objectNode();
        for (Map.Entry<String, JsonNode> field : after.properties()) {
            JsonNode old = before.get(field.getKey());
            ArrayNode delta = old == null ? replace(field.getValue()) : between(old, field.getValue());
            if (delta != null) {
                changes.set(field.getKey(), delta);
            }
        }
        ArrayNode removed = NODES.arrayNode();
        for (Iterator<String> names = before.fieldNames(); names.hasNext(); ) {
            String name = names.next();
            if (!after.has(name)) {
                removed.add(name);
            }
        }
        ArrayNode delta = NODES.arrayNode().add(OBJECT).add(changes);
        return removed.isEmpty() ? delta : delta.add(removed);
    }

    private static ArrayNode betweenArrays(ArrayNode before, ArrayNode after) {
        ObjectNode changes = NODES.objectNode();
        for (int i = 0; i < after.size(); i++) {
            ArrayNode delta = i < before.size() ? between(before.get(i), after.get(i)) : replace(after.get(i));
            if (delta != null) {
                changes.set(Integer.toString(i), delta);
            }
        }
        return NODES.arrayNode().add(ARRAY).add(after.size()).add(changes);
    }
}
