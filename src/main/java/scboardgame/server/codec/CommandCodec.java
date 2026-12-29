package scboardgame.server.codec;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import engine.command.Command;
import java.lang.reflect.RecordComponent;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * The inbound (client → engine) command codec (architecture.md §4.2): the <b>one</b> place that
 * enumerates the {@code Command} variants. A command arrives as {@code {"@type": "<SimpleName>",
 * …fields}}; this class looks the {@code @type} up in {@link #REGISTRY}, then reconstructs every
 * field generically through {@link IdCodec#decode} (ids, enums, the sealed {@code Upgrade}, the
 * {@code Attachment} payload, the {@code Map<ResourceCardId, Integer>} payment as an array of
 * entries — all recursively). It also exposes the symmetric outbound encoder so command round-trip
 * tests and {@code GET /legal-commands} (S3) can serialize {@code Command}s.
 *
 * <h2>Discriminator split (architecture.md §4.4 — decided once, applied everywhere)</h2>
 * Inbound commands use {@code "@type"} as the top-level variant selector; every other sealed union
 * (outbound events/rejections/state unions <em>and</em> inbound nested unions like {@code Upgrade}
 * and {@code ResourceCardId}) uses {@code "@kind"}. So a purchase command reads
 * {@code {"@type":"PurchaseBuildingOrModule", "upgrade":{"@kind":"Building","id":"…"}, …}}. (The
 * {@code @} prefix keeps both tags collision-proof against real components named {@code type}/{@code
 * kind} — {@code PlaceOrder.type}, {@code GameEnded.kind} — a deviation from architecture.md §4.4's
 * bare {@code "type"}/{@code "kind"} forced by the actual engine shapes.)
 *
 * <h2>Strictness</h2>
 * An unknown {@code type}, a missing/extra field, an unparseable id, or a wrong node type throws
 * {@link DecodeError} (S3 → HTTP 400). The codec never guesses or partially constructs a command.
 * It guarantees <em>well-formedness</em> only; a well-formed but illegal command flows to {@code
 * reduce} and returns a {@link engine.command.Rejection}.
 *
 * <p>{@link #REGISTRY} is hand-maintained on purpose: adding an engine {@code Command} means adding
 * one line here, and {@code CodecContractTest} fails the build (naming the uncovered variant) if a
 * new permitted subtype is ever missing — the drift alarm. This is exactly what caught engine M8
 * (combat): {@code Command.getPermittedSubclasses()} grew from 26 to 40, all fourteen new variants
 * (skirmish arrangement/support/card-placement/resolution/retreat) added here under the
 * "Combat" heading (the M8 battle rule family) — none of them needed a new id shape, only the pre-existing
 * {@code PlayerId}/{@code OrderId}/{@code UnitId}/{@code CardId}/{@code RouteId} plus the new
 * {@code CombatCardSlot} enum, which {@link IdCodec} already handles generically. Engine M9 (combat
 * cards/keywords/abilities) grew it again, 40 to 48: eight new variants (start-of-battle abilities,
 * Cloaking's withdraw-or-decline choice, Recall, and the two end-of-battle forced-casualty choices —
 * end-of-Destroy-Units and splash) added here under the "Combat abilities (M9)" heading — again no
 * new id shape, only {@code PlayerId}/{@code OrderId}/{@code UnitId}/{@code CardId}/{@code
 * ResourceCardId} the generic {@link IdCodec} reconstructor already covers. Engine M10.2/M10.4
 * (research order, special orders) grew it 48 to 52: four new variants added here under the
 * "Research & special orders (M10.2/M10.4)" heading — again no new id shape. Engine M11.1–M11.6
 * (event-card effects) grew it again, 52 to 65: thirteen new variants added here under the
 * "Event-card effects (M11.1–M11.6)" heading — the first commands to declare {@code
 * org.pcollections} container fields ({@code PlayEventCard.cards} a {@code PVector<EventCardId>},
 * {@code UseSpecializedStrategy.cards} a {@code PSet<CardId>}), which is what pushed {@link IdCodec}
 * to convert by raw type ({@code PVector}/{@code PSet}) ahead of the generic {@code Collection}
 * branch — see {@code IdCodec.decodeParameterized}.
 */
public final class CommandCodec {

    /**
     * The top-level command discriminator key. Uses a leading {@code @} (see {@link
     * OutboundJson#KIND_KEY}) so it can never collide with a real component name — {@code
     * Command.PlaceOrder} has a component literally named {@code type}.
     */
    public static final String TYPE_KEY = "@type";

    private static final Map<String, Class<? extends Command>> REGISTRY = buildRegistry();

    private CommandCodec() {
    }

    private static Map<String, Class<? extends Command>> buildRegistry() {
        LinkedHashMap<String, Class<? extends Command>> registry = new LinkedHashMap<>();
        // Setup / Galaxy (SET-*/GAL-*).
        register(registry, Command.ChooseFaction.class);
        register(registry, Command.PlacePlanet.class);
        register(registry, Command.PlaceBase.class);
        register(registry, Command.DeclineBasePlacement.class);
        register(registry, Command.PlaceZAxisRoute.class);
        register(registry, Command.PlaceStartingForces.class);
        // Planning (PLAN-*).
        register(registry, Command.PlaceOrder.class);
        // Execution (EXEC-*).
        register(registry, Command.RevealOrder.class);
        register(registry, Command.ExecuteOrder.class);
        register(registry, Command.TakeEventCardOption.class);
        register(registry, Command.PassBuildStep.class);
        // Build (BLD-*).
        register(registry, Command.BuildWorkers.class);
        register(registry, Command.BuildTransport.class);
        register(registry, Command.BuildUnit.class);
        register(registry, Command.BuildBase.class);
        register(registry, Command.PurchaseBuildingOrModule.class);
        // Mobilize (MOB-*).
        register(registry, Command.MoveUnit.class);
        register(registry, Command.TransportUnit.class);
        register(registry, Command.LiftBase.class);
        register(registry, Command.PassMobilizeStep.class);
        // Voluntary destruction (UNIT-BG-070).
        register(registry, Command.DestroyUnit.class);
        register(registry, Command.DestroyBase.class);
        register(registry, Command.DestroyTransport.class);
        // Regrouping (REGR-*).
        register(registry, Command.PlayEventCard.class);
        register(registry, Command.DeclineEventCards.class);
        // Accelerated Progress's second half (rulesEngine cf028d6). The engine no longer resolves a
        // mid-turn Event-card draw inside the `PlayEventCard` that triggered it: it draws, parks the
        // card at `EventCardLocation.DrawnForImmediateExecution`, and only this command finishes
        // executing it. Nothing special for the codec — `resolutions` is the same
        // `Map<EventCardId, EventCardResolution>` shape `PlayEventCard` already round-trips.
        register(registry, Command.ResolveDrawnEventCard.class);
        register(registry, Command.DiscardCombatCards.class);
        // Combat (BATTLE-*/M8).
        register(registry, Command.PairSkirmish.class);
        register(registry, Command.UnpairSkirmish.class);
        register(registry, Command.ConfirmArrangement.class);
        register(registry, Command.AssignSupport.class);
        register(registry, Command.UnassignSupport.class);
        register(registry, Command.ConfirmSupport.class);
        register(registry, Command.PlaceStandardCard.class);
        register(registry, Command.PlaceReinforcementCard.class);
        register(registry, Command.PlaceCombatCardFromDeck.class);
        register(registry, Command.UnplaceCombatCard.class);
        register(registry, Command.ConfirmCardPlacement.class);
        register(registry, Command.ResolveSkirmish.class);
        register(registry, Command.ChooseSkirmishTarget.class);
        register(registry, Command.Retreat.class);
        register(registry, Command.DestroyExcessUnits.class);
        // Combat abilities (M9).
        register(registry, Command.UseStartOfBattleAbility.class);
        register(registry, Command.UseConsume.class);
        register(registry, Command.PassStartOfBattleAbilities.class);
        register(registry, Command.ChooseEndOfDestroyUnitsCasualty.class);
        register(registry, Command.WithdrawCloakedUnit.class);
        register(registry, Command.DeclineCloakWithdrawal.class);
        register(registry, Command.UseRecall.class);
        register(registry, Command.ChooseSplashCasualty.class);
        // Research & special orders (M10.2/M10.4).
        register(registry, Command.DrawResearchCombatCards.class);
        register(registry, Command.PassResearchStep.class);
        register(registry, Command.PurchaseTechnology.class);
        register(registry, Command.ChooseSpecialResearchCapability.class);
        // Event-card effects (M11.1-M11.6).
        register(registry, Command.UseEventCardStartOfBattleAbility.class);
        register(registry, Command.UseRetreatEventCard.class);
        register(registry, Command.UseAdaptiveStrategy.class);
        register(registry, Command.ChooseAdaptiveStrategyCard.class);
        register(registry, Command.UseIndustrialStrategy.class);
        register(registry, Command.UseProgressiveStrategy.class);
        register(registry, Command.UseSpecializedStrategy.class);
        register(registry, Command.DeclineStrategyChoice.class);
        register(registry, Command.UsePreemptiveAction.class);
        register(registry, Command.DeclinePreemptiveAction.class);
        register(registry, Command.UseUnexpectedAction.class);
        register(registry, Command.DeclineUnexpectedAction.class);
        register(registry, Command.UseDoubleTime.class);
        // ── Brood War (engine BW1-BW10, `.engine-ref` 70a79f8 -> 0e05081) ───────────────────────
        // 66 -> 99. Every variant below is additive: none needed a new IdCodec branch, because
        // each one is built from ids/enums/sealed unions/pcollections the generic reconstructor
        // already covers. The genuinely new *shapes* it reaches through are all records or sealed
        // interfaces — `LeadershipCardId(Faction, Stage, int)`, `GuardTokenId(PlayerId, int)`,
        // `HeroRetaliationTarget`, `LeadershipCardResolution`, `CollateralDamageChoice`,
        // `Map<ResourceType, Integer>` — i.e. exactly the four categories `IdCodec.decodeClass`
        // enumerates. See CodecContractTest for the drift counts this move carries.
        //
        // Leadership cards (BW3): the simultaneous secret Stage-I/Stage-II choice.
        register(registry, Command.ChooseLeadershipCard.class);
        // Leadership-card-held units (BW3.9/BW3.11: Covert Operations, Conclave Fleet).
        register(registry, Command.BuildUnitOntoLeadershipCard.class);
        register(registry, Command.MoveUnitsFromLeadershipCard.class);
        register(registry, Command.UseConclaveFleetReaction.class);
        // Order-reveal reaction window (Decision D12): the generic decline plus Maelstrom's use.
        register(registry, Command.DeclineOrderRevealReaction.class);
        register(registry, Command.UseMaelstromReaction.class);
        // Board installations (BW4: The Overmind, Warp Gate, Storage Facilities).
        register(registry, Command.PlaceInstallation.class);
        register(registry, Command.UseWarpGateRelocation.class);
        register(registry, Command.DeclineWarpGateRelocation.class);
        // Regrouping-phase Leadership effects (BW3.8/BW3.10: resource tokens, undepletion).
        register(registry, Command.ChooseRegroupingResourceTokens.class);
        register(registry, Command.UndepleteResourceCards.class);
        // The Defend order & guard tokens (BW6).
        register(registry, Command.UseDefendOrder.class);
        register(registry, Command.MoveUnitForDefend.class);
        register(registry, Command.TransportUnitForDefend.class);
        register(registry, Command.PassDefendMoveUnits.class);
        register(registry, Command.UseGuardToken.class);
        // The three new modules (BW7: Defensive, Assist, Offensive). Assist and Offensive are
        // flags on existing commands (`TransportUnit.useOffensiveModule`), not variants of their
        // own; only the Defensive module's swap is a command.
        register(registry, Command.UseDefensiveModule.class);
        // New combat keywords (BW8/BW9): Collateral Damage, forced destroy, Recharge, Infest
        // Command Center.
        register(registry, Command.ChooseCollateralDamageTarget.class);
        register(registry, Command.ChooseForcedDestroyTarget.class);
        register(registry, Command.ChooseStartOfBattleForcedDestroyTarget.class);
        register(registry, Command.UseRecharge.class);
        register(registry, Command.DeclineRecharge.class);
        register(registry, Command.UseInfestCommandCenterSwap.class);
        register(registry, Command.DeclineInfestCommandCenterSwap.class);
        // Heroes & Stage II Leadership cards (BW10).
        register(registry, Command.PlaceHero.class);
        register(registry, Command.RespawnHero.class);
        register(registry, Command.DeclineHeroRespawn.class);
        register(registry, Command.ChooseHeroRetaliationTarget.class);
        register(registry, Command.DeclineHeroRetaliation.class);
        register(registry, Command.ResearchFreeHeroTechnology.class);
        register(registry, Command.DeclineFreeHeroTechnology.class);
        register(registry, Command.SearchCombatDeck.class);
        register(registry, Command.UseHeroStartOfBattleAbility.class);
        // ── BW10.11-BW10.13 and the Stage III Leadership cards (BW11), `.engine-ref` 1af0191 ->
        // 5124302 ─────────────────────────────────────────────────────────────────────────────────
        // 99 -> 110. Additive again, and again no new IdCodec branch: the one genuinely new id
        // these reach is `ConquestPointTokenId(PlayerId, int)` — outbound only, on
        // `Event.ConquestPointTokenPlaced` — while the commands themselves are built from
        // `PlayerId`/`PlanetId`/`UnitDefId`/`UnitId`/`OrderId`/`RouteId`/`TransportId` plus
        // `List`/`Set`, all of which the generic reconstructor already covers.
        // `CommandCodecRoundTripTest` decodes one of each.
        //
        // Tactical Mastery's special conquest-point tokens (BW10.12).
        register(registry, Command.PlaceConquestPointToken.class);
        // Make Do With Little's free worker or transport per Build order (BW10.11).
        register(registry, Command.BuildFreeWorker.class);
        register(registry, Command.BuildFreeTransport.class);
        // Khala Devotee's optional end-of-Planning order-stack rotation (BW10.13).
        register(registry, Command.RotateOrderStack.class);
        register(registry, Command.DeclineOrderStackRotation.class);
        // Stage III Leadership cards (BW11): Scorched Earth Policy's free units, Psi-Disruptor's
        // planet choice and forced retreat, Return To Aiur, Ultimate Sacrifice, and The Will Of
        // The Conclave's optional bonus order placement.
        register(registry, Command.PlaceFreeLeadershipUnit.class);
        register(registry, Command.ChoosePsiDisruptorPlanet.class);
        register(registry, Command.RetreatFromPsiDisruptor.class);
        register(registry, Command.UseReturnToAiur.class);
        register(registry, Command.UseUltimateSacrifice.class);
        register(registry, Command.DeclineBonusOrderPlacement.class);
        // Brood War Event cards (BW11), `.engine-ref` 5124302 -> 401b8b1: 110 -> 111. Desperate
        // Measures is played in place of `ExecuteOrder` on a revealed special order, so it is its
        // own top-level command, like Double Time, rather than a `PlayEventCard` resolution.
        register(registry, Command.UseDesperateMeasures.class);
        // `.engine-ref` 401b8b1 -> 6e614ce: 111 -> 112. Subtle Planning (rulesEngine #39) is played
        // during the Leadership choice to defer its holder's choice, so it is its own top-level
        // command. Fortified Position (#40) and Inspiring Leadership (#42) ride `PlayEventCard` as
        // new `EventCardResolution` branches; Heroic Strategy (#41) needs no command at all.
        register(registry, Command.UseSubtlePlanning.class);
        // Optional rules (BW12/BW13): Disposable Special Orders and Survival. 112 -> 114.
        register(registry, Command.ExecuteOrderRemovingToken.class);
        register(registry, Command.TakeOwedResourceTokens.class);
        register(registry, Command.Forfeit.class);
        register(registry, Command.Undo.class);
        register(registry, Command.MoveFactionChoice.class);
        register(registry, Command.PickUpScenarioItem.class);
        register(registry, Command.ChooseScenarioEventCards.class);
        register(registry, Command.RepairBunker.class);
        return Collections.unmodifiableMap(registry);
    }

    private static void register(Map<String, Class<? extends Command>> registry, Class<? extends Command> variant) {
        registry.put(variant.getSimpleName(), variant);
    }

    /** The set of command {@code type} discriminators this codec decodes; the contract test checks it. */
    public static Set<String> registeredTypes() {
        return REGISTRY.keySet();
    }

    /** Parses a JSON string into a {@code Command}, strictly. Malformed JSON is itself a {@link DecodeError}. */
    public static Command decode(String json) {
        JsonNode node;
        try {
            node = OutboundJson.mapper().readTree(json);
        } catch (JsonProcessingException e) {
            throw new DecodeError("not well-formed JSON", e);
        }
        return decode(node);
    }

    /** Reconstructs a {@code Command} from a parsed JSON tree, strictly (architecture.md §4.2). */
    public static Command decode(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw new DecodeError("a command must be a JSON object");
        }
        JsonNode typeNode = node.get(TYPE_KEY);
        if (typeNode == null || !typeNode.isTextual()) {
            throw new DecodeError("a command must carry a string \"" + TYPE_KEY + "\" discriminator");
        }
        String type = typeNode.textValue();
        Class<? extends Command> variant = REGISTRY.get(type);
        if (variant == null) {
            throw new DecodeError("unknown command type \"" + type + "\"");
        }
        return variant.cast(IdCodec.decodeRecordObject(variant, node, TYPE_KEY));
    }

    /** Serializes a {@code Command} as {@code {"@type": "<SimpleName>", …fields}} (symmetry with {@link #decode}). */
    public static ObjectNode encode(Command command) {
        ObjectNode object = OutboundJson.mapper().createObjectNode();
        object.put(TYPE_KEY, command.getClass().getSimpleName());
        for (RecordComponent component : command.getClass().getRecordComponents()) {
            object.set(component.getName(), OutboundJson.encode(invoke(component, command)));
        }
        return object;
    }

    /** Convenience string form of {@link #encode(Command)}. */
    public static String encodeToString(Command command) {
        return encode(command).toString();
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
