package scboardgame.server.codec;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.lang.reflect.Constructor;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.pcollections.HashTreePSet;
import org.pcollections.PSet;
import org.pcollections.PVector;
import org.pcollections.TreePVector;

/**
 * The id encoding/decoding seam (architecture.md §4.4, plan.md Hurdle 2), applied identically
 * inbound and outbound so the catalog dump and the live feed agree on how a typed id looks on the
 * wire. Encoding routes to the one generic rule in {@link OutboundJson} (single-component record
 * wrapping a scalar → bare value; composite record → object; sealed id → object + {@code "kind"}).
 *
 * <p>Decoding is the harder direction — JSON plus a target {@link Type} must be turned back into a
 * concrete value — and is where the id shapes actually bite ({@code OrderId}'s four components, the
 * sealed {@code ResourceCardId}, ids nested inside ids like {@code UnitId(PlayerId, UnitDefId, int)}). The
 * reconstructor here is <b>fully generic</b>: it drives off {@link Class#getRecordComponents()} and
 * {@link Class#getPermittedSubclasses()}, so the very same code reconstructs an id, a nested
 * payload record ({@code Attachment}, the sealed {@code Upgrade}), a {@code List}/{@code Set}/{@code
 * Map} field, or an {@code Optional} — which is why {@link CommandCodec} can enumerate the 40
 * command variants once and then reconstruct every field through this one method. It is strict:
 * any malformed input throws {@link DecodeError}, never a partial value.
 *
 * <p><b>Verified id shapes (against the engine sources — several differ from the phase-doc brief,
 * which is exactly why the reconstructor is generic rather than hand-written):</b> single-scalar
 * ids are {@code PlayerId(String)}, {@code PlanetId(String)}, {@code CardId(int)}, {@code
 * RouteId(int)}, {@code EventCardId(int)}, {@code UnitDefId(String)}, {@code BuildingDefId(String)},
 * {@code PlanetDefId(String)}. Composite ids are {@code UnitId(PlayerId, UnitDefId, int)}, {@code
 * BaseId(PlayerId, int)}, {@code TransportId(PlayerId, int)}, {@code ModuleDefId(Race, ModuleType)},
 * {@code OrderId(PlayerId, OrderType, boolean, int)}, {@code RouteEndpoint(PlanetId, Side)}, and the
 * sealed {@code ResourceCardId} ({@code AreaResourceCardId(PlanetId, int)} | {@code
 * PermanentResourceId(PlayerId, int)}).
 *
 * <p><b>PCollections-typed fields (engine M11):</b> {@code org.pcollections.PVector} extends {@code
 * java.util.List} and {@code PSet} extends {@code java.util.Set}, so a field declared as one of them
 * ({@code Command.PlayEventCard.cards}, {@code Command.UseSpecializedStrategy.cards}, {@code
 * EventCardResolution.GainTransportsChoice.routes}, {@code EventCardResolution.DepleteAreasChoice.
 * areas}, {@code EventCardResolution.RelocateUnitsChoice.units}) type-checks against the generic
 * {@code Collection} branch below. It does not, however, construct correctly there: the canonical
 * record constructor is invoked reflectively, and a plain {@code ArrayList}/{@code LinkedHashSet}
 * handed to a {@code PVector}/{@code PSet}-typed parameter throws {@code IllegalArgumentException}
 * at construction time (a 500, not the 400 a malformed request should produce) rather than at any
 * earlier type-check. {@link #decodeParameterized} converts by raw type ({@code TreePVector.from}/
 * {@code HashTreePSet.from}) before falling back to the plain {@code java.util} reconstruction.
 */
public final class IdCodec {

    private IdCodec() {
    }

    /** Encodes an id (or any value) to JSON via the one shared outbound rule — the id-encoding seam. */
    public static JsonNode encode(Object id) {
        return OutboundJson.encode(id);
    }

    /**
     * Reconstructs a value of static type {@code type} from {@code node}, strictly. Handles
     * scalars, enums, records (id-unwrap and structured), sealed unions (via {@code "kind"}), and
     * the container types {@code Optional}/{@code List}/{@code Set}/{@code Map}. Throws {@link
     * DecodeError} on any malformed input.
     */
    public static Object decode(Type type, JsonNode node) {
        if (type instanceof ParameterizedType parameterized) {
            return decodeParameterized(parameterized, node);
        }
        if (type instanceof Class<?> raw) {
            return decodeClass(raw, node);
        }
        throw new DecodeError("unsupported target type " + type);
    }

    private static Object decodeParameterized(ParameterizedType type, JsonNode node) {
        Class<?> raw = (Class<?>) type.getRawType();
        Type[] args = type.getActualTypeArguments();
        if (raw == Optional.class) {
            return (node == null || node.isNull()) ? Optional.empty() : Optional.of(decode(args[0], node));
        }
        if (Map.class.isAssignableFrom(raw)) {
            requireArray(node, raw);
            Map<Object, Object> map = new LinkedHashMap<>();
            for (JsonNode entry : node) {
                if (!entry.isObject() || !entry.has("key") || !entry.has("value")) {
                    throw new DecodeError("each " + raw.getSimpleName()
                            + " entry must be a {\"key\":…, \"value\":…} object");
                }
                map.put(decode(args[0], entry.get("key")), decode(args[1], entry.get("value")));
            }
            return map;
        }
        if (Collection.class.isAssignableFrom(raw)) {
            requireArray(node, raw);
            List<Object> items = new ArrayList<>();
            for (JsonNode element : node) {
                items.add(decode(args[0], element));
            }
            // PVector/PSet (org.pcollections) both extend java.util's List/Set respectively, so they
            // type-check against the generic Collection branch below — but the canonical record
            // constructor for a PCollections-typed field (Command.PlayEventCard.cards,
            // Command.UseSpecializedStrategy.cards, EventCardResolution.GainTransportsChoice.routes,
            // EventCardResolution.DepleteAreasChoice.areas, EventCardResolution.RelocateUnitsChoice.units
            // — the first inbound fields to use them, M11) is invoked reflectively, which does NOT
            // auto-convert an ArrayList/LinkedHashSet to the declared PVector/PSet type: it throws
            // IllegalArgumentException (surfacing as a 500, not a 400). Convert by raw type first.
            if (PVector.class.isAssignableFrom(raw)) {
                return TreePVector.from(items);
            }
            if (PSet.class.isAssignableFrom(raw)) {
                return HashTreePSet.from(items);
            }
            return Set.class.isAssignableFrom(raw) ? new LinkedHashSet<>(items) : items;
        }
        throw new DecodeError("unsupported parameterized type " + raw.getName());
    }

    private static Object decodeClass(Class<?> type, JsonNode node) {
        if (type == String.class) {
            return requireTextual(node, "a string").textValue();
        }
        if (type == boolean.class || type == Boolean.class) {
            if (!node.isBoolean()) {
                throw new DecodeError("expected a boolean but got " + node.getNodeType());
            }
            return node.booleanValue();
        }
        if (type == int.class || type == Integer.class) {
            return requireIntegral(node).intValue();
        }
        if (type == long.class || type == Long.class) {
            return requireIntegral(node).longValue();
        }
        if (type == short.class || type == Short.class) {
            return (short) requireIntegral(node).intValue();
        }
        if (type == byte.class || type == Byte.class) {
            return (byte) requireIntegral(node).intValue();
        }
        if (type == double.class || type == Double.class) {
            if (!node.isNumber()) {
                throw new DecodeError("expected a number but got " + node.getNodeType());
            }
            return node.doubleValue();
        }
        if (type == float.class || type == Float.class) {
            if (!node.isNumber()) {
                throw new DecodeError("expected a number but got " + node.getNodeType());
            }
            return (float) node.doubleValue();
        }
        if (type == char.class || type == Character.class) {
            String text = requireTextual(node, "a single-character string").textValue();
            if (text.length() != 1) {
                throw new DecodeError("expected a single-character string but got \"" + text + "\"");
            }
            return text.charAt(0);
        }
        if (type.isEnum()) {
            return decodeEnum(type, node);
        }
        if (type.isRecord()) {
            return decodeRecord(type, node);
        }
        if (type.isInterface() && type.isSealed()) {
            return decodeSealed(type, node);
        }
        throw new DecodeError("cannot decode a " + type.getName()
                + " — inbound values must be scalars / enums / records / sealed unions / collections");
    }

    private static Object decodeEnum(Class<?> type, JsonNode node) {
        String name = requireTextual(node, "an enum name for " + type.getSimpleName()).textValue();
        for (Object constant : type.getEnumConstants()) {
            if (((Enum<?>) constant).name().equals(name)) {
                return constant;
            }
        }
        throw new DecodeError("\"" + name + "\" is not a " + type.getSimpleName() + " constant");
    }

    private static Object decodeRecord(Class<?> type, JsonNode node) {
        if (OutboundJson.isScalarUnwrap(type)) {
            RecordComponent only = type.getRecordComponents()[0];
            return construct(type, new Object[] {decode(only.getGenericType(), node)});
        }
        String discriminator = OutboundJson.sealedKindOf(type) != null ? OutboundJson.KIND_KEY : null;
        return decodeRecordObject(type, node, discriminator);
    }

    private static Object decodeSealed(Class<?> sealed, JsonNode node) {
        if (!node.isObject()) {
            throw new DecodeError(sealed.getSimpleName() + " must be a JSON object carrying a \"" + OutboundJson.KIND_KEY + "\"");
        }
        JsonNode kindNode = node.get(OutboundJson.KIND_KEY);
        if (kindNode == null || !kindNode.isTextual()) {
            throw new DecodeError(sealed.getSimpleName() + " must carry a string \"" + OutboundJson.KIND_KEY + "\" discriminator");
        }
        String kind = kindNode.textValue();
        for (Class<?> variant : sealed.getPermittedSubclasses()) {
            if (variant.getSimpleName().equals(kind)) {
                return decodeRecordObject(variant, node, OutboundJson.KIND_KEY);
            }
        }
        throw new DecodeError("unknown kind \"" + kind + "\" for " + sealed.getSimpleName());
    }

    /** Collections that clients and journals from before the field don't carry. */
    private static final Set<String> ABSENT_AS_EMPTY = Set.of("GainUnitsChoice.destroyed");

    /**
     * The strict object-shaped record reconstruction shared by nested sealed variants (discriminator
     * {@code "@kind"}) and {@link CommandCodec}'s top-level command envelope (discriminator {@code
     * "@type"}): every component must be present (an {@code Optional} component may be absent or
     * null, and those in {@link #ABSENT_AS_EMPTY} may be absent), and no unexpected field may appear beyond the components and the discriminator.
     */
    static Object decodeRecordObject(Class<?> type, JsonNode node, String discriminator) {
        if (!node.isObject()) {
            throw new DecodeError(type.getSimpleName() + " must be a JSON object");
        }
        RecordComponent[] components = type.getRecordComponents();
        Set<String> allowed = new HashSet<>();
        for (RecordComponent component : components) {
            allowed.add(component.getName());
        }
        if (discriminator != null) {
            allowed.add(discriminator);
        }
        Iterator<String> present = node.fieldNames();
        while (present.hasNext()) {
            String field = present.next();
            if (!allowed.contains(field)) {
                throw new DecodeError("unexpected field \"" + field + "\" for " + type.getSimpleName());
            }
        }
        Object[] args = new Object[components.length];
        for (int i = 0; i < components.length; i++) {
            RecordComponent component = components[i];
            JsonNode value = node.get(component.getName());
            boolean optional = component.getType() == Optional.class;
            if (value == null) {
                if (optional) {
                    args[i] = Optional.empty();
                    continue;
                }
                if (ABSENT_AS_EMPTY.contains(type.getSimpleName() + "." + component.getName())) {
                    args[i] = decode(component.getGenericType(), JsonNodeFactory.instance.arrayNode());
                    continue;
                }
                throw new DecodeError("missing field \"" + component.getName() + "\" for " + type.getSimpleName());
            }
            if (value.isNull() && !optional) {
                throw new DecodeError(
                        "field \"" + component.getName() + "\" of " + type.getSimpleName() + " must not be null");
            }
            args[i] = decode(component.getGenericType(), value);
        }
        return construct(type, args);
    }

    private static Object construct(Class<?> recordType, Object[] args) {
        RecordComponent[] components = recordType.getRecordComponents();
        Class<?>[] parameterTypes = new Class<?>[components.length];
        for (int i = 0; i < components.length; i++) {
            parameterTypes[i] = components[i].getType();
        }
        try {
            Constructor<?> canonical = recordType.getDeclaredConstructor(parameterTypes);
            canonical.setAccessible(true);
            return canonical.newInstance(args);
        } catch (ReflectiveOperationException e) {
            throw new DecodeError("failed to construct " + recordType.getSimpleName() + " from decoded fields", e);
        }
    }

    private static void requireArray(JsonNode node, Class<?> raw) {
        if (node == null || !node.isArray()) {
            throw new DecodeError("expected a JSON array for " + raw.getSimpleName() + " but got "
                    + (node == null ? "nothing" : node.getNodeType()));
        }
    }

    private static JsonNode requireTextual(JsonNode node, String what) {
        if (node == null || !node.isTextual()) {
            throw new DecodeError("expected " + what + " but got "
                    + (node == null ? "nothing" : node.getNodeType()));
        }
        return node;
    }

    private static JsonNode requireIntegral(JsonNode node) {
        if (node == null || !node.isIntegralNumber()) {
            throw new DecodeError("expected an integer but got "
                    + (node == null ? "nothing" : node.getNodeType()));
        }
        return node;
    }
}
