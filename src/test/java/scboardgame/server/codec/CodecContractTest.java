package scboardgame.server.codec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import engine.command.Command;
import engine.command.Rejection;
import engine.event.Event;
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
 * <p>The verified surface counts as measured here (printed on run): {@code Command} = 65,
 * {@code RedactedEvent} = 116, {@code Rejection} = 119 (as of engine {@code e16f7ae}'s gap-fix
 * catch-up, which added {@code RedactedEvent.WorkerMovedToUnavailablePool} and {@code
 * Rejection.UnitAlreadyMovedThisOrder} — up from 115/118 at M11.6, 26/54/52 at S2's original
 * writing, 40/70/80 at engine M8, 48/83/94 at engine M9, 48/83/96 at engine M10.1; this is the
 * drift the alarm was built to catch). These are asserted so a silent engine change is loud.
 *
 * <p><b>Raw {@code Event} (see {@link #EVENT_SURFACE_COUNT}), added by persistence P2 task 1.</b> Before P2 the alarm covered
 * {@code Command}, {@code RedactedEvent} and {@code Rejection} but <em>not</em> raw {@code Event},
 * because nothing ever handed the serializer one — the redaction boundary always intervened. P2's
 * {@code PostgresJournal} stores raw events, putting {@code OutboundJson.encode(Event)} on the
 * commit path, so that gap is now closed (see {@link #outboundJsonCanSerializeEveryRawEventVariant()}).
 */
class CodecContractTest {

    /**
     * Measured, not guessed — see {@link #outboundJsonCanSerializeEveryRawEventVariant()}. Equal to
     * {@code RedactedEvent}'s 117 today because redaction is currently variant-preserving (one
     * redacted counterpart per raw event); that is an observation, not a guarantee, which is exactly
     * why the two are asserted independently rather than one being derived from the other.
     *
     * <p>116 -&gt; 117 picked up by moving {@code .engine-ref} to {@code 70a79f8}: rulesEngine
     * {@code cf028d6} splits Accelerated Progress into a two-command reveal-then-resolve flow and
     * adds {@code Event.EventCardDrawnForImmediateExecution(PlayerId, EventCardId)} for the draw
     * half. Its redacted counterpart carries the same asymmetric shape {@code
     * EventCardsRevealedToOwner} already uses — an {@code Optional<EventCardId>} present only for
     * the drawer — which the reflective walker already handles, so this is a count bump only.
     *
     * <p><b>117 -&gt; 173: the Brood War surface (BW3-BW11), absorbed in one pass.</b> This alarm had
     * been unable to run at all — the test sources stopped compiling at the engine's BW2 payment
     * refactor — so this is not one milestone's drift but every one since. What was actually
     * verified for the new variants is what this test does and no more: the reflective shape walk
     * ({@code assertShapeEncodable}) reaches every component of all 173 raw variants and finds
     * nothing the serializer cannot encode. Nothing was audited
     * variant-by-variant the way the individual bumps above were, and the jump is too large for that
     * to be honest; the per-variant justification the entries above carry resumes with the next
     * bump.
     */
    private static final int EVENT_SURFACE_COUNT = 173;

    /**
     * The engine's sealed {@code Rejection} surface, as a named constant so a bump is one edit
     * rather than two (the literal and the message) — matching {@link #EVENT_SURFACE_COUNT}'s own
     * shape. 124 -> 125 with rulesEngine's {@code Rejection.PlanningScheduleExhausted}
     * (sc-boardgame/rulesEngine#20 / PR #19), picked up by moving {@code .engine-ref} to
     * {@code 6527e4d}. 125 -> 127 picked up by moving {@code .engine-ref} to {@code 7794f23}
     * (rulesEngine {@code main}), which carries two independent gap-fixes each adding one variant:
     * {@code Rejection.InvalidTechCardChoice} ({@code 1b171ae}, closes rulesEngine issue #16 —
     * {@code Command.ChooseSpecialResearchCapability} gained an {@code Optional<CardId> card}
     * naming which purchased Technology copy moves to hand for {@code TECH_CARD_TO_HAND}) and
     * {@code Rejection.NoStandardCombatCardRemaining} ({@code 22e273e}, an {@code RCH_BG_080}
     * gap-fix for a Combat-card draw+discard pool that ran out entirely).
     *
     * <p>127 -&gt; 130 picked up by moving {@code .engine-ref} to {@code 70a79f8}, all three from
     * rulesEngine {@code cf028d6}'s Accelerated Progress split: {@code
     * RecursiveEventCardResolutionMustBeResolvedFirst} (an ordinary {@code PlayEventCard}/{@code
     * DeclineEventCards} while a drawn card is still unresolved), {@code
     * NoRecursiveEventCardResolutionPending} (a {@code ResolveDrawnEventCard} naming a card you do
     * not owe), and {@code EventDeckExhausted} (defensive — no base-game mechanic reshuffles the
     * Event deck, so the engine's own Javadoc calls it presently unreachable).
     *
     * <p><b>130 -&gt; 191: the Brood War surface (BW3-BW11), absorbed in one pass.</b> This alarm had
     * been unable to run at all — the test sources stopped compiling at the engine's BW2 payment
     * refactor — so this is not one milestone's drift but every one since. What was actually
     * verified for the new variants is what this test does and no more: the shape walk reaches every component of all
     * 191 variants, AND every one of them still ends in a {@code RuleId} component, which is this
     * test's own structural rule for a rejection (architecture.md §4.1). Nothing was audited
     * variant-by-variant the way the individual bumps above were, and the jump is too large for that
     * to be honest; the per-variant justification the entries above carry resumes with the next
     * bump.
     */
    private static final int REJECTION_SURFACE_COUNT = 191;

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
        // 65 -> 66 with rulesEngine cf028d6's `Command.ResolveDrawnEventCard`, picked up by moving
        // `.engine-ref` to 70a79f8. See CommandCodec's own registry comment for why it is a plain
        // registry entry and nothing more.
        //
        // 66 -> 99: the Brood War command surface (BW3-BW11), all 33 registered in one pass — see
        // `CommandCodec`'s own Brood War block. Unlike the count, this one is NOT taken on trust:
        // the two assertions above are set differences against the engine's own
        // `getPermittedSubclasses()`, so 99 here means every engine command has a registry entry
        // and no entry names a command the engine dropped.
        assertEquals(99, permitted.size(), "verified Command surface count drifted from 99");
    }

    @Test
    void outboundSerializerCoversEveryRedactedEventVariant() {
        Set<Class<?>> visiting = new HashSet<>();
        for (Class<?> variant : RedactedEvent.class.getPermittedSubclasses()) {
            assertShapeEncodable(variant, visiting, variant.getSimpleName());
        }
        int count = RedactedEvent.class.getPermittedSubclasses().length;
        System.out.println("[contract] RedactedEvent permitted subtypes = " + count);
        // 116 -> 117: `RedactedEvent.EventCardDrawnForImmediateExecution` — see EVENT_SURFACE_COUNT.
        // 117 -> 173: the Brood War surface, same pass — see EVENT_SURFACE_COUNT's own note. Still
        // equal to the raw `Event` count, so redaction remains variant-preserving across the
        // expansion; that stays an observation the two independent asserts happen to agree on, not
        // a guarantee either derives from the other.
        assertEquals(173, count, "verified RedactedEvent surface count drifted from 173");
    }

    /**
     * The raw-{@link Event} arm of the alarm, added by persistence P2 task 1 (plan.md §4 hurdle 4).
     * Until P2, {@code OutboundJson} was only ever handed a {@link RedactedEvent} — the redaction
     * boundary meant a raw {@code Event} never reached the serializer at all, so this hierarchy was
     * genuinely uncovered. P2's {@code PostgresJournal} stores raw, un-redacted events (plan.md §6
     * decision 7) via {@code OutboundJson.encode} on the commit hot path, so a future engine event
     * carrying a shape the reflective walker can't handle would become a <em>mid-game write
     * failure</em> — a durably-unrecordable command — instead of a build failure. This closes that:
     * the two hierarchies now drift-alarm independently, because {@code RedactedEvent} covering a
     * shape is no evidence its raw counterpart does (redaction can replace a component's type
     * outright, e.g. a concrete card id becoming a hidden-card placeholder).
     */
    @Test
    void outboundJsonCanSerializeEveryRawEventVariant() {
        Set<Class<?>> visiting = new HashSet<>();
        for (Class<?> variant : Event.class.getPermittedSubclasses()) {
            assertShapeEncodable(variant, visiting, variant.getSimpleName());
        }
        int count = Event.class.getPermittedSubclasses().length;
        System.out.println("[contract] Event permitted subtypes = " + count);
        assertEquals(EVENT_SURFACE_COUNT, count, "verified raw Event surface count drifted from " + EVENT_SURFACE_COUNT);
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
        assertEquals(
                REJECTION_SURFACE_COUNT,
                count,
                "verified Rejection surface count drifted from " + REJECTION_SURFACE_COUNT);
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

    /**
     * Proves the raw-{@link Event} arm of the alarm bites (P2 task 1's "verify it bites" —
     * the counterpart to {@link #theAlarmBitesWhenAVariantIsDropped()} for the shape-walk half of
     * the alarm rather than the registry-coverage half).
     *
     * <p>The {@code Event} arm can't be bitten by <em>dropping</em> a variant the way the {@code
     * CommandCodec} registry can: it doesn't compare two sets, it walks each permitted subtype's
     * shape, so its failure mode is "a variant carries a shape {@code OutboundJson} can't
     * serialize". Reflection can't add such a variant to the engine's sealed {@code Event}, so the
     * bite is demonstrated by feeding the very same {@code assertShapeEncodable} walker a local
     * record standing in for that future event — one whose component is a bare (non-record,
     * non-sealed, non-scalar) class, the exact shape that would otherwise surface as a mid-game
     * durable-write failure. The failure must name the offending path, not just fail.
     */
    @Test
    void theRawEventAlarmBitesWhenAVariantCarriesAnUnserializableShape() {
        AssertionError bite = assertThrows(AssertionError.class, () ->
                assertShapeEncodable(HypotheticalFutureEvent.class, new HashSet<>(), "HypotheticalFutureEvent"));
        assertTrue(bite.getMessage().contains("HypotheticalFutureEvent.opaque"),
                "the failure must name the path to the unserializable component, got: " + bite.getMessage());
        assertTrue(bite.getMessage().contains(Opaque.class.getName()),
                "the failure must name the offending type, got: " + bite.getMessage());

        // And the same walker accepts the shape the real Event hierarchy actually uses, so the
        // bite above is evidence of a real discriminating check rather than a walker that
        // rejects everything.
        assertShapeEncodable(WellShapedEvent.class, new HashSet<>(), "WellShapedEvent");
    }

    /** A shape {@code OutboundJson} genuinely cannot walk — a bare class, neither record nor sealed union. */
    private static final class Opaque {
    }

    /** Stands in for a future {@code Event} variant that carries {@link Opaque}. */
    private record HypotheticalFutureEvent(int seq, Opaque opaque) {
    }

    /** The control: the same shape real {@code Event} variants use (scalars, records, collections). */
    private record WellShapedEvent(int amount, java.util.List<String> targets, Optional<RuleId> rule) {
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
