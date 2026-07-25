package scboardgame.server.codec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import engine.command.Command;
import engine.command.Rejection;
import engine.rules.RuleId;
import engine.view.PlayerView;
import engine.view.RedactedEvent;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * The drift alarm (architecture.md §4.3, phase doc Task 5). It reflects over the engine's sealed
 * hierarchies and asserts the codec covers every permitted subtype — so the moment the engine adds
 * a {@code Command} the registry doesn't list, or a {@code RedactedEvent}/{@code Rejection} whose
 * shape the reflective serializer can't walk, the <em>server build</em> fails naming the uncovered
 * variant, rather than shipping a runtime gap.
 *
 * <p>The verified surface counts as measured here (printed on run): {@code Command} = 48,
 * {@code RedactedEvent} = 83, {@code Rejection} = 96 (as of engine M10.1's {@code BuildUnit}
 * destroy-cost field — up from 26/54/52 at S2's original writing, 40/70/80 at engine M8, 48/83/94
 * at engine M9; this is the drift the alarm was built to catch). These are asserted so a silent
 * engine change is loud.
 */
class CodecContractTest {

    @Test
    void commandCodecRegistryCoversEveryCommandVariant() {
        Set<String> permitted = simpleNames(Command.class.getPermittedSubclasses());
        Set<String> uncovered = uncovered(permitted, CommandCodec.registeredTypes());
        assertTrue(uncovered.isEmpty(),
                "CommandCodec is missing a registry entry for: " + uncovered
                        + " — add it in CommandCodec (architecture.md §4.2)");
        // Also flag a registry entry for a command the engine no longer has.
        Set<String> stale = uncovered(CommandCodec.registeredTypes(), permitted);
        assertTrue(stale.isEmpty(), "CommandCodec registers a command the engine no longer defines: " + stale);
        System.out.println("[contract] Command permitted subtypes = " + permitted.size());
        assertEquals(48, permitted.size(), "verified Command surface count drifted from 48");
    }

    @Test
    void outboundSerializerCoversEveryRedactedEventVariant() {
        Set<Class<?>> visiting = new HashSet<>();
        for (Class<?> variant : RedactedEvent.class.getPermittedSubclasses()) {
            assertShapeEncodable(variant, visiting, variant.getSimpleName());
        }
        int count = RedactedEvent.class.getPermittedSubclasses().length;
        System.out.println("[contract] RedactedEvent permitted subtypes = " + count);
        assertEquals(83, count, "verified RedactedEvent surface count drifted from 83");
    }

    @Test
    void outboundSerializerCoversEveryRejectionVariant() {
        Set<Class<?>> visiting = new HashSet<>();
        for (Class<?> variant : Rejection.class.getPermittedSubclasses()) {
            assertShapeEncodable(variant, visiting, variant.getSimpleName());
            RecordComponent[] components = variant.getRecordComponents();
            assertTrue(components.length >= 1
                            && components[components.length - 1].getType() == RuleId.class,
                    variant.getSimpleName() + " must end in a RuleId rule component (architecture.md §4.1)");
        }
        int count = Rejection.class.getPermittedSubclasses().length;
        System.out.println("[contract] Rejection permitted subtypes = " + count);
        assertEquals(96, count, "verified Rejection surface count drifted from 96");
    }

    @Test
    void outboundSerializerCoversPlayerView() {
        // PlayerView embeds a full GameState, so this walks the entire outbound state graph shape.
        assertShapeEncodable(PlayerView.class, new HashSet<>(), "PlayerView");
    }

    /**
     * Proves the alarm bites: drop one entry from a copy of the registry's coverage and confirm the
     * same coverage check reports exactly that variant as uncovered. (The real registry can't be
     * mutated, so this simulates a dropped {@code CommandCodec} entry — the failure mode the
     * production test above guards.)
     */
    @Test
    void theAlarmBitesWhenAVariantIsDropped() {
        Set<String> permitted = simpleNames(Command.class.getPermittedSubclasses());
        Set<String> coveredMinusOne = new TreeSet<>(CommandCodec.registeredTypes());
        String dropped = coveredMinusOne.iterator().next();
        coveredMinusOne.remove(dropped);

        Set<String> uncovered = uncovered(permitted, coveredMinusOne);
        assertEquals(Set.of(dropped), uncovered,
                "the coverage check must report exactly the dropped variant");

        // And show that an assertion built on it actually fails the build.
        AssertionError bite = assertThrows(AssertionError.class, () ->
                assertTrue(uncovered.isEmpty(), "CommandCodec is missing a registry entry for: " + uncovered));
        assertTrue(bite.getMessage().contains(dropped), "the failure message must name the uncovered variant");
    }

    // -- helpers --

    private static Set<String> simpleNames(Class<?>[] classes) {
        Set<String> names = new TreeSet<>();
        for (Class<?> c : classes) {
            names.add(c.getSimpleName());
        }
        return names;
    }

    private static Set<String> uncovered(Set<String> required, Set<String> covered) {
        return required.stream().filter(name -> !covered.contains(name))
                .collect(Collectors.toCollection(TreeSet::new));
    }

    /**
     * Asserts {@code type} is serializable by {@link OutboundJson} <em>by construction</em>: it is
     * a scalar / enum / record (whose components recursively are) / sealed union of records /
     * {@code Optional} / {@code List} / {@code Set} / {@code Map} of encodable types. A new event
     * carrying a shape the serializer can't walk (e.g. a bare class, or a non-sealed interface)
     * fails here, naming the path to it.
     */
    private static void assertShapeEncodable(Type type, Set<Class<?>> visiting, String path) {
        if (type instanceof ParameterizedType parameterized) {
            Class<?> raw = (Class<?>) parameterized.getRawType();
            Type[] args = parameterized.getActualTypeArguments();
            if (raw == Optional.class) {
                assertShapeEncodable(args[0], visiting, path + "?");
            } else if (Map.class.isAssignableFrom(raw)) {
                assertShapeEncodable(args[0], visiting, path + ".key");
                assertShapeEncodable(args[1], visiting, path + ".value");
            } else if (Collection.class.isAssignableFrom(raw)) {
                assertShapeEncodable(args[0], visiting, path + "[]");
            } else {
                fail("OutboundJson cannot serialize parameterized type " + raw.getName() + " at " + path);
            }
            return;
        }
        Class<?> cls = (Class<?>) type;
        if (OutboundJson.isScalar(cls) || cls.isEnum()) {
            return;
        }
        if (cls.isRecord()) {
            if (!visiting.add(cls)) {
                return;
            }
            for (RecordComponent component : cls.getRecordComponents()) {
                assertShapeEncodable(component.getGenericType(), visiting, path + "." + component.getName());
            }
            return;
        }
        if (cls.isInterface() && cls.isSealed()) {
            for (Class<?> variant : cls.getPermittedSubclasses()) {
                assertShapeEncodable(variant, visiting, path + "(" + variant.getSimpleName() + ")");
            }
            return;
        }
        fail("OutboundJson cannot serialize type " + cls.getName() + " at " + path
                + " — it is not a scalar / enum / record / sealed union / collection");
    }
}
