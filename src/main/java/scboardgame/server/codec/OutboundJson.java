package scboardgame.server.codec;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import engine.command.Rejection;
import engine.view.PlayerView;
import engine.view.RedactedEvent;
import java.lang.reflect.RecordComponent;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;

/**
 * The outbound (engine → client) serializer (architecture.md §4.1): one generic, reflection-driven
 * pass over record components / sealed subtypes / enums / {@code Optional} / {@code List} / {@code
 * Set} / {@code Map} / primitives, following the exact conventions {@code
 * engine.catalog.CatalogExporter} already committed to so the catalog dump and the live feed agree.
 * It covers <em>every</em> {@link RedactedEvent}, {@link PlayerView}, and {@link Rejection} variant
 * with no per-variant code — a new engine event/rejection serializes for free (the failure mode
 * {@code CatalogExporter} was made generic to avoid). The {@link CodecContractTest} is what keeps
 * that promise honest as the sealed hierarchies grow.
 *
 * <h2>Wire conventions (architecture.md §4.4)</h2>
 * <ul>
 *   <li>a record → a JSON object, one key per component in declaration order;
 *   <li>a record that is a <b>sealed-union variant</b> → additionally tagged {@code "@kind":
 *       "<SimpleName>"} (outbound discriminator; inbound commands use {@code "@type"} — see {@link
 *       CommandCodec}). The {@code @} prefix keeps the tag collision-proof against a real component
 *       named {@code kind}/{@code type} (see {@link #KIND_KEY});
 *   <li>a <b>single-component record wrapping a primitive/{@code String}</b> that is <em>not</em> a
 *       sealed variant (i.e. an id such as {@code CardId(int)} / {@code PlayerId(String)}) →
 *       the bare scalar (the "id unwrap rule"); composite ids ({@code OrderId}, {@code
 *       RouteEndpoint}) and the sealed {@code ResourceCardId} stay structured objects;
 *   <li>an enum → its {@code name()};
 *   <li>an {@code Optional} → its value, or JSON {@code null} when empty (documented choice: a
 *       present-but-null key, never an omitted one, so the object shape is stable and round-trips);
 *   <li>a {@code List}/{@code Set} → a JSON array;
 *   <li>a {@code Map} → a JSON <b>array of {@code {"key":…, "value":…}} entries</b> (a composite-id
 *       key can't be a JSON object key, so entries are used uniformly for every map).
 * </ul>
 *
 * <p><b>One deliberate divergence from {@code CatalogExporter}:</b> the id-unwrap rule here is
 * additionally guarded by "not a sealed variant", so a single-scalar <em>event</em> variant like
 * {@code RedactedEvent.EventDeckAssembled(int)} still serializes as {@code {"kind":…,"deckSize":…}}
 * rather than collapsing to a bare number. Ids are never sealed variants, so id encoding stays
 * identical to the catalog dump; only sealed single-scalar variants differ, which the catalog has
 * none of.
 */
public final class OutboundJson {

    /** The command/event envelope's schema tag (architecture.md §4.4). Distinct from the catalog's own version. */
    public static final int API_VERSION = 1;

    /**
     * The discriminator key for outbound sealed unions. Uses a leading {@code @} (not a legal Java
     * identifier) so it can never collide with a real record component name — which the plain
     * {@code "kind"} of architecture.md §4.4 does: {@code RedactedEvent.GameEnded} and {@code
     * Frame.GameOverFrame} both have a component literally named {@code kind}. Inbound commands use
     * {@link CommandCodec#TYPE_KEY} for the same reason ({@code PlaceOrder} has a {@code type}
     * component).
     */
    public static final String KIND_KEY = "@kind";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private OutboundJson() {
    }

    /** The shared mapper; also used by {@link CommandCodec} for parsing and node construction. */
    public static ObjectMapper mapper() {
        return MAPPER;
    }

    /** Serializes any value on the outbound surface into a Jackson tree, per the conventions above. */
    public static JsonNode encode(Object value) {
        if (value == null) {
            return NODES.nullNode();
        }
        if (value instanceof String s) {
            return NODES.textNode(s);
        }
        if (value instanceof Boolean b) {
            return NODES.booleanNode(b);
        }
        if (value instanceof Double || value instanceof Float) {
            return NODES.numberNode(((Number) value).doubleValue());
        }
        if (value instanceof Number n) {
            return NODES.numberNode(n.longValue());
        }
        if (value instanceof Character c) {
            return NODES.textNode(String.valueOf(c));
        }
        if (value instanceof Enum<?> e) {
            return NODES.textNode(e.name());
        }
        if (value instanceof Optional<?> optional) {
            return optional.isPresent() ? encode(optional.get()) : NODES.nullNode();
        }
        if (value instanceof Map<?, ?> map) {
            return encodeMap(map);
        }
        if (value instanceof Collection<?> collection) {
            ArrayNode array = NODES.arrayNode();
            for (Object element : collection) {
                array.add(encode(element));
            }
            return array;
        }
        Class<?> type = value.getClass();
        if (type.isRecord()) {
            return encodeRecord(value, type);
        }
        throw new IllegalArgumentException(
                "OutboundJson cannot serialize a " + type.getName() + " — the outbound surface must be "
                        + "records / sealed unions of records / enums / Optional / List / Set / Map / primitives "
                        + "(architecture.md §4.1). This is a genuine drift signal: a new engine shape needs support.");
    }

    private static JsonNode encodeMap(Map<?, ?> map) {
        ArrayNode array = NODES.arrayNode();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            ObjectNode encoded = NODES.objectNode();
            encoded.set("key", encode(entry.getKey()));
            encoded.set("value", encode(entry.getValue()));
            array.add(encoded);
        }
        return array;
    }

    private static JsonNode encodeRecord(Object value, Class<?> type) {
        if (isScalarUnwrap(type)) {
            return encode(invoke(type.getRecordComponents()[0], value));
        }
        ObjectNode object = NODES.objectNode();
        String kind = sealedKindOf(type);
        if (kind != null) {
            object.put(KIND_KEY, kind);
        }
        for (RecordComponent component : type.getRecordComponents()) {
            object.set(component.getName(), encode(invoke(component, value)));
        }
        return object;
    }

    // -- envelopes (architecture.md §4.4): every payload carries apiVersion; events also carry seq --

    /** The event-feed envelope: {@code {"apiVersion", "seq", "event": <kind-tagged redacted event>}}. */
    public static ObjectNode eventEnvelope(long seq, RedactedEvent event) {
        ObjectNode envelope = NODES.objectNode();
        envelope.put("apiVersion", API_VERSION);
        envelope.put("seq", seq);
        envelope.set("event", encode(event));
        return envelope;
    }

    /** The bootstrap/reconnect envelope: {@code {"apiVersion", "view": <PlayerView>}}. */
    public static ObjectNode viewEnvelope(PlayerView view) {
        ObjectNode envelope = NODES.objectNode();
        envelope.put("apiVersion", API_VERSION);
        envelope.set("view", encode(view));
        return envelope;
    }

    /**
     * The S5 {@code GET /api/view} envelope: {@code {"apiVersion", "seq": <watermark>, "view":
     * <PlayerView>}} — {@code seq} is the resume point a client's next {@code Last-Event-ID} SSE
     * connection should use (the highest journal {@code seq} already reflected in {@code view},
     * read atomically with it by {@code GameHost.viewWithWatermark} — architecture.md §5.4/§6).
     */
    public static ObjectNode viewEnvelope(long watermark, PlayerView view) {
        ObjectNode envelope = viewEnvelope(view);
        envelope.put("seq", watermark);
        return envelope;
    }

    /**
     * The S5 re-bootstrap control signal (architecture.md §5.4's "too far behind / cold client"):
     * {@code {"apiVersion", "watermark": <seq>}}, sent as the data of a distinct SSE {@code
     * bootstrap-required} event (never as a normal {@code message}/{@code eventEnvelope} delivery,
     * so a client can't mistake it for a real redacted event). {@code watermark} is the {@code seq}
     * the server was at when it gave up on replaying from the retained window — a client fetches
     * {@code GET /api/view} next and resumes the live feed from <em>that</em> fresh snapshot's own
     * {@code seq} (which will be at least this one), never from this value directly.
     */
    public static ObjectNode bootstrapRequiredEnvelope(long watermark) {
        ObjectNode envelope = NODES.objectNode();
        envelope.put("apiVersion", API_VERSION);
        envelope.put("watermark", watermark);
        return envelope;
    }

    /** The refusal envelope: {@code {"apiVersion", "rejection": <kind-tagged rejection, RuleId as name()>}}. */
    public static ObjectNode rejectionEnvelope(Rejection rejection) {
        ObjectNode envelope = NODES.objectNode();
        envelope.put("apiVersion", API_VERSION);
        envelope.set("rejection", encode(rejection));
        return envelope;
    }

    // -- shape helpers, shared with IdCodec's decode side so encode and decode classify identically --

    /**
     * The id-unwrap test: exactly one component wrapping a primitive/{@code String}, and the record
     * is <em>not</em> a sealed-union variant. True for ids ({@code CardId}, {@code PlayerId}, …),
     * false for composite ids and for single-scalar sealed variants.
     */
    static boolean isScalarUnwrap(Class<?> recordType) {
        RecordComponent[] components = recordType.getRecordComponents();
        if (components.length != 1) {
            return false;
        }
        if (sealedKindOf(recordType) != null) {
            return false;
        }
        return isScalar(components[0].getType());
    }

    /** Whether {@code type} is a primitive or its boxed form (or {@code String}) — a JSON scalar leaf. */
    static boolean isScalar(Class<?> type) {
        return type == String.class
                || type == int.class || type == Integer.class
                || type == long.class || type == Long.class
                || type == short.class || type == Short.class
                || type == byte.class || type == Byte.class
                || type == double.class || type == Double.class
                || type == float.class || type == Float.class
                || type == boolean.class || type == Boolean.class
                || type == char.class || type == Character.class;
    }

    /** The {@code "kind"} tag for a record that implements a sealed interface, else {@code null}. */
    static String sealedKindOf(Class<?> recordType) {
        for (Class<?> iface : recordType.getInterfaces()) {
            if (iface.isSealed()) {
                return recordType.getSimpleName();
            }
        }
        return null;
    }

    private static Object invoke(RecordComponent component, Object target) {
        try {
            return component.getAccessor().invoke(target);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(
                    "failed to read component " + component.getName() + " of " + target.getClass(), e);
        }
    }
}
