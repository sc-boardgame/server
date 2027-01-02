package scboardgame.server.codec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import engine.catalog.BuildingDefId;
import engine.catalog.Faction;
import engine.catalog.InstallationDefId;
import engine.catalog.ModuleDefId;
import engine.catalog.PlanetDefId;
import engine.catalog.Race;
import engine.catalog.ResourceType;
import engine.catalog.Side;
import engine.catalog.Stage;
import engine.catalog.UnitDefId;
import engine.command.CollateralDamageChoice;
import engine.command.Command;
import engine.command.EventCardResolution;
import engine.command.Payment;
import engine.state.BaseId;
import engine.state.CardId;
import engine.state.CombatCardSlot;
import engine.state.EventCardId;
import engine.state.GuardTokenId;
import engine.state.HeroRetaliationTarget;
import engine.state.InstallationId;
import engine.state.LeadershipCardId;
import engine.state.LeadershipCardResolution;
import engine.state.ModuleType;
import engine.state.OrderId;
import engine.state.OrderType;
import engine.state.PlanetId;
import engine.state.PlayerId;
import engine.state.ResourceCardId;
import engine.state.RouteEndpoint;
import engine.state.RouteId;
import engine.state.ScenarioItem;
import engine.state.SpecialResearchCapability;
import engine.state.TransportId;
import engine.state.UnitId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.pcollections.HashTreePSet;
import org.pcollections.PSet;
import org.pcollections.PVector;
import org.pcollections.TreePVector;

/**
 * Command round-trip for <em>every</em> variant (phase doc Tests): {@code Command → JSON → Command}
 * equals the original, with the composite-id and container-carrying shapes called out explicitly,
 * plus the strictness guarantees (unknown type / missing / extra / null → {@link DecodeError},
 * never a partial command). Field values are synthetic-but-well-formed — the codec guarantees
 * well-formedness only, so legality is irrelevant here.
 */
class CommandCodecRoundTripTest {

    private static final PlayerId PLAYER = new PlayerId("player1");
    private static final PlanetId PLANET = new PlanetId("Chau Sara");
    private static final UnitDefId UNIT_DEF = new UnitDefId("terran_marine");
    private static final OrderId ORDER = new OrderId(PLAYER, OrderType.MOBILIZE, false, 0);
    private static final RouteId ROUTE = new RouteId(5);
    private static final UnitId UNIT = new UnitId(PLAYER, UNIT_DEF, 0);
    private static final Map<ResourceCardId, Integer> WORKER_ASSIGNMENT = Map.of(
            new ResourceCardId.AreaResourceCardId(PLANET, 2), 1,
            new ResourceCardId.PermanentResourceId(PLAYER, 3), 2);

    /**
     * The ordinary base-game payment shape: workers only, no resource tokens. Engine {@code
     * c4e7869} (BW2) wrapped the bare {@code Map<ResourceCardId, Integer>} every purchase command
     * used to carry in {@code engine.command.Payment}, which pairs it with a {@code
     * Map<ResourceType, Integer>} of mineral/gas tokens to discard alongside it ({@code
     * RES-BW-105}). The convenience constructor used here leaves {@code tokens} empty, so this
     * constant means exactly what {@code PAYMENT} meant before — see {@link
     * #paymentCarriesResourceTokensBothWays()} for the Brood War half.
     */
    private static final Payment PAYMENT = new Payment(WORKER_ASSIGNMENT);

    private static void assertRoundTrips(Command command) {
        ObjectNode json = CommandCodec.encode(command);
        assertEquals(command.getClass().getSimpleName(), json.get(CommandCodec.TYPE_KEY).textValue(),
                "the outbound envelope must be tagged with the variant's simple name");
        Command back = CommandCodec.decode(json);
        assertEquals(command, back, "command must round-trip unchanged");
        // And through the string form, exercising the full parse path.
        assertEquals(command, CommandCodec.decode(CommandCodec.encodeToString(command)));
    }

    @Test
    void everyCommandVariantRoundTrips() {
        // Setup / Galaxy.
        assertRoundTrips(new Command.ChooseFaction(PLAYER, Faction.KERRIGAN));
        assertRoundTrips(new Command.PlacePlanet(PLAYER, PLANET, Optional.empty()));
        assertRoundTrips(new Command.PlacePlanet(PLAYER, PLANET,
                Optional.of(new Command.PlacePlanet.Attachment(new PlanetId("Umoja"), Side.NORTH, Side.SOUTH))));
        assertRoundTrips(new Command.PlaceBase(PLAYER, PLANET, 1));
        assertRoundTrips(new Command.DeclineBasePlacement(PLAYER));
        assertRoundTrips(new Command.PlaceZAxisRoute(PLAYER,
                new RouteEndpoint(PLANET, Side.NORTH), new RouteEndpoint(new PlanetId("Umoja"), Side.SOUTH)));
        assertRoundTrips(new Command.PlaceStartingForces(PLAYER, List.of(0, 1, 2), ROUTE));
        assertRoundTrips(new Command.PlaceStartingForces(PLAYER, List.of(), Optional.empty()));
        // Planning.
        assertRoundTrips(new Command.PlaceOrder(PLAYER, OrderType.BUILD, PLANET, false));
        assertRoundTrips(new Command.PlaceOrder(PLAYER, OrderType.BUILD, PLANET, true));
        // Execution.
        assertRoundTrips(new Command.RevealOrder(PLAYER, PLANET));
        assertRoundTrips(new Command.ExecuteOrder(PLAYER, ORDER));
        assertRoundTrips(new Command.TakeEventCardOption(PLAYER, ORDER));
        assertRoundTrips(new Command.PassBuildStep(PLAYER, ORDER));
        // Build.
        assertRoundTrips(new Command.BuildWorkers(PLAYER, ORDER, 3, PAYMENT, false));
        assertRoundTrips(new Command.BuildTransport(PLAYER, ORDER, ROUTE, PAYMENT, false));
        assertRoundTrips(new Command.BuildUnit(PLAYER, ORDER, UNIT_DEF, 2, PAYMENT, Set.of(), false));
        assertRoundTrips(new Command.BuildBase(PLAYER, ORDER, 2, PAYMENT, false));
        assertRoundTrips(new Command.PurchaseBuildingOrModule(PLAYER, ORDER,
                new Command.PurchaseBuildingOrModule.Upgrade.Building(new BuildingDefId("terran_barracks")), PAYMENT,
                false));
        assertRoundTrips(new Command.PurchaseBuildingOrModule(PLAYER, ORDER,
                new Command.PurchaseBuildingOrModule.Upgrade.Module(new ModuleDefId(Race.TERRAN, ModuleType.SUPPLY)),
                PAYMENT, false));
        // Mobilize.
        assertRoundTrips(new Command.MoveUnit(PLAYER, ORDER, new UnitId(PLAYER, UNIT_DEF, 3), 4));
        assertRoundTrips(new Command.TransportUnit(PLAYER, ORDER, new UnitId(PLAYER, UNIT_DEF, 3), ROUTE, 4));
        assertRoundTrips(new Command.LiftBase(PLAYER, ORDER, new BaseId(PLAYER, 1), 4));
        assertRoundTrips(new Command.PassMobilizeStep(PLAYER, ORDER));
        // Voluntary destruction.
        assertRoundTrips(new Command.DestroyUnit(PLAYER, new UnitId(PLAYER, UNIT_DEF, 3)));
        assertRoundTrips(new Command.DestroyBase(PLAYER, new BaseId(PLAYER, 1)));
        assertRoundTrips(new Command.DestroyTransport(PLAYER, new TransportId(PLAYER, 2)));
        // Regrouping.
        assertRoundTrips(new Command.PlayEventCard(PLAYER, new EventCardId(9)));
        assertRoundTrips(new Command.DeclineEventCards(PLAYER));
        assertRoundTrips(new Command.DiscardCombatCards(PLAYER, Set.of(new CardId(7), new CardId(8))));
        // Combat (BATTLE-*/M8).
        assertRoundTrips(new Command.PairSkirmish(PLAYER, ORDER, new UnitId(PLAYER, UNIT_DEF, 3), new UnitId(PLAYER, UNIT_DEF, 4)));
        assertRoundTrips(new Command.UnpairSkirmish(PLAYER, ORDER, 0));
        assertRoundTrips(new Command.ConfirmArrangement(PLAYER, ORDER));
        assertRoundTrips(new Command.AssignSupport(PLAYER, ORDER, new UnitId(PLAYER, UNIT_DEF, 5), 1));
        assertRoundTrips(new Command.UnassignSupport(PLAYER, ORDER, new UnitId(PLAYER, UNIT_DEF, 5)));
        assertRoundTrips(new Command.ConfirmSupport(PLAYER, ORDER));
        assertRoundTrips(new Command.PlaceStandardCard(PLAYER, ORDER, 0, new CardId(11)));
        assertRoundTrips(new Command.PlaceReinforcementCard(PLAYER, ORDER, 0, new CardId(12)));
        assertRoundTrips(new Command.PlaceCombatCardFromDeck(PLAYER, ORDER, 0));
        assertRoundTrips(new Command.UnplaceCombatCard(PLAYER, ORDER, 0, CombatCardSlot.STANDARD));
        assertRoundTrips(new Command.UnplaceCombatCard(PLAYER, ORDER, 0, CombatCardSlot.REINFORCEMENT));
        assertRoundTrips(new Command.ConfirmCardPlacement(PLAYER, ORDER));
        assertRoundTrips(new Command.ResolveSkirmish(PLAYER, ORDER, 0));
        assertRoundTrips(new Command.ChooseSkirmishTarget(PLAYER, ORDER, 0, new UnitId(PLAYER, UNIT_DEF, 6)));
        assertRoundTrips(new Command.Retreat(
                PLAYER, ORDER, List.of(new UnitId(PLAYER, UNIT_DEF, 3), new UnitId(PLAYER, UNIT_DEF, 4)), Optional.of(ROUTE), 2));
        assertRoundTrips(new Command.Retreat(PLAYER, ORDER, List.of(new UnitId(PLAYER, UNIT_DEF, 3)), Optional.empty(), 1));
        assertRoundTrips(new Command.DestroyExcessUnits(PLAYER, ORDER, List.of(new UnitId(PLAYER, UNIT_DEF, 3))));
        // Combat abilities (M9).
        assertRoundTrips(new Command.UseStartOfBattleAbility(PLAYER, ORDER, new CardId(20), PAYMENT));
        assertRoundTrips(new Command.UseConsume(PLAYER, ORDER, new CardId(21), Optional.of(new UnitId(PLAYER, UNIT_DEF, 7))));
        assertRoundTrips(new Command.UseConsume(PLAYER, ORDER, new CardId(21), Optional.empty()));
        assertRoundTrips(new Command.PassStartOfBattleAbilities(PLAYER, ORDER));
        assertRoundTrips(new Command.ChooseEndOfDestroyUnitsCasualty(PLAYER, ORDER, 0, new UnitId(PLAYER, UNIT_DEF, 8)));
        assertRoundTrips(new Command.WithdrawCloakedUnit(PLAYER, ORDER, 0, 3));
        assertRoundTrips(new Command.DeclineCloakWithdrawal(PLAYER, ORDER, 0));
        assertRoundTrips(new Command.UseRecall(PLAYER, ORDER, new UnitId(PLAYER, UNIT_DEF, 9), 2));
        assertRoundTrips(new Command.ChooseSplashCasualty(PLAYER, ORDER, new UnitId(PLAYER, UNIT_DEF, 10)));
        // Research & special orders (M10.2/M10.4).
        assertRoundTrips(new Command.DrawResearchCombatCards(PLAYER, ORDER));
        assertRoundTrips(new Command.PassResearchStep(PLAYER, ORDER));
        assertRoundTrips(new Command.PurchaseTechnology(PLAYER, ORDER, "terran_missile_pods", PAYMENT));
        assertRoundTrips(new Command.ChooseSpecialResearchCapability(
                PLAYER, ORDER, SpecialResearchCapability.DRAW_EVENT_CARD, Optional.empty()));
        assertRoundTrips(new Command.ChooseSpecialResearchCapability(
                PLAYER, ORDER, SpecialResearchCapability.TECH_CARD_TO_HAND, Optional.of(new CardId(43))));
        // Event-card effects (M11.1-M11.6).
        assertRoundTrips(new Command.UseEventCardStartOfBattleAbility(PLAYER, ORDER, new EventCardId(30)));
        assertRoundTrips(new Command.UseRetreatEventCard(PLAYER, ORDER, new EventCardId(31), 1));
        assertRoundTrips(new Command.UseRetreatEventCard(
                PLAYER, ORDER, new EventCardId(31), 1, List.of(UNIT, new UnitId(PLAYER, UNIT_DEF, 3))));
        assertRoundTrips(new Command.UseAdaptiveStrategy(PLAYER, ORDER, 0, new EventCardId(32)));
        assertRoundTrips(new Command.ChooseAdaptiveStrategyCard(PLAYER, ORDER, 0, new CardId(33)));
        assertRoundTrips(new Command.UseIndustrialStrategy(PLAYER, new EventCardId(34), PAYMENT));
        assertRoundTrips(new Command.UseProgressiveStrategy(PLAYER, new EventCardId(35)));
        assertRoundTrips(new Command.UseSpecializedStrategy(
                PLAYER, new EventCardId(36), HashTreePSet.from(List.of(new CardId(37), new CardId(38)))));
        assertRoundTrips(new Command.DeclineStrategyChoice(PLAYER, new EventCardId(39)));
        assertRoundTrips(new Command.UsePreemptiveAction(
                PLAYER, new EventCardId(40), OrderType.BUILD, false, PLANET));
        assertRoundTrips(new Command.DeclinePreemptiveAction(PLAYER));
        assertRoundTrips(new Command.UseUnexpectedAction(
                PLAYER, new EventCardId(41), OrderType.MOBILIZE, true, PLANET));
        assertRoundTrips(new Command.DeclineUnexpectedAction(PLAYER));
        assertRoundTrips(new Command.UseDoubleTime(PLAYER, ORDER, new EventCardId(42)));
    }

    /**
     * Combat commands introduced no new id shapes ({@code PlayerId}/{@code OrderId}/{@code
     * UnitId}/{@code CardId}/{@code RouteId} were already known composite/scalar ids), only the new
     * {@code CombatCardSlot} enum — but {@link Command.Retreat} is the first {@code Command} to
     * combine a {@code List} of composite ids with an {@code Optional} id in the same record, so it
     * gets its own explicit round-trip coverage (phase doc: call out composite-id/container shapes).
     */
    @Test
    void retreatRoundTripsListAndOptionalOfCompositeIds() {
        UnitId first = new UnitId(PLAYER, UNIT_DEF, 1);
        UnitId second = new UnitId(PLAYER, UNIT_DEF, 2);
        Command.Retreat withRoute = new Command.Retreat(PLAYER, ORDER, List.of(first, second), Optional.of(ROUTE), 3);
        ObjectNode json = CommandCodec.encode(withRoute);
        assertTrue(json.get("units").isArray(), "a List must encode as a JSON array");
        assertEquals(2, json.get("units").size());
        assertEquals(withRoute, CommandCodec.decode(json));

        Command.Retreat withoutRoute = new Command.Retreat(PLAYER, ORDER, List.of(first), Optional.empty(), 0);
        ObjectNode withoutRouteJson = CommandCodec.encode(withoutRoute);
        assertTrue(withoutRouteJson.get("route").isNull(),
                "an empty Optional must encode as present-but-null, never omitted");
        assertEquals(withoutRoute, CommandCodec.decode(withoutRouteJson));
    }

    /**
     * {@link Command.BuildUnit} (M10.1) gained a trailing {@code Set<UnitId> destroys} field for a
     * tech-required unit's destroy cost. Unlike {@link Command.Retreat}'s {@code List<UnitId>}, a
     * {@code Set} must round-trip <em>order-insensitively</em> — asserted here via {@code equals} on
     * the decoded command — while still encoding as a plain JSON array, and an empty set must
     * round-trip too (the common case: most builds destroy nothing).
     */
    @Test
    void buildUnitDestroysSetRoundTripsOrderInsensitively() {
        UnitId first = new UnitId(PLAYER, UNIT_DEF, 3);
        UnitId second = new UnitId(PLAYER, UNIT_DEF, 4);
        Command.BuildUnit withDestroys =
                new Command.BuildUnit(PLAYER, ORDER, UNIT_DEF, 2, PAYMENT, Set.of(first, second), false);
        ObjectNode json = CommandCodec.encode(withDestroys);
        assertTrue(json.get("destroys").isArray(), "a Set must encode as a JSON array");
        assertEquals(2, json.get("destroys").size());
        assertEquals(withDestroys, CommandCodec.decode(json), "a Set round-trips regardless of iteration order");

        Command.BuildUnit noDestroys = new Command.BuildUnit(PLAYER, ORDER, UNIT_DEF, 2, PAYMENT, Set.of(), false);
        ObjectNode noDestroysJson = CommandCodec.encode(noDestroys);
        assertTrue(noDestroysJson.get("destroys").isArray(), "an empty Set must still encode as a JSON array");
        assertEquals(0, noDestroysJson.get("destroys").size());
        assertEquals(noDestroys, CommandCodec.decode(noDestroysJson));
    }

    /**
     * {@link Command.RevealOrder} was re-shaped from {@code (player, order: OrderId)} to
     * {@code (player, planet: PlanetId)}: naming a specific {@code OrderId} demanded the caller know
     * an engine-assigned index it had no principled way to track, so {@code
     * ExecutionDecider.decideRevealOrder} now resolves the top-of-stack order itself and the command
     * only needs to say which planet. Pinned explicitly (beyond the generic round-trip above) so a
     * future accidental revert to the {@code OrderId} shape fails here by field name, not just by a
     * compile error in a test that happens to still use an {@code OrderId}-shaped constant.
     */
    @Test
    void revealOrderTakesPlayerAndPlanetNotAnOrderId() {
        Command.RevealOrder command = new Command.RevealOrder(PLAYER, PLANET);
        ObjectNode json = CommandCodec.encode(command);
        assertEquals("RevealOrder", json.get(CommandCodec.TYPE_KEY).textValue());
        assertEquals(PLANET.name(), json.get("planet").textValue(), "the wire field must be \"planet\"");
        assertTrue(!json.has("order"), "RevealOrder must no longer carry an \"order\" field");
        assertEquals(2, json.size() - 1, "RevealOrder must carry exactly player+planet, plus the @type tag");
        assertEquals(command, CommandCodec.decode(json));
    }

    /** {@link Command.UnplaceCombatCard}'s {@code CombatCardSlot} field round-trips as an enum name. */
    @Test
    void unplaceCombatCardSlotEncodesAsEnumName() {
        Command.UnplaceCombatCard command =
                new Command.UnplaceCombatCard(PLAYER, ORDER, 0, CombatCardSlot.REINFORCEMENT);
        ObjectNode json = CommandCodec.encode(command);
        assertEquals("REINFORCEMENT", json.get("slot").textValue());
        assertEquals(command, CommandCodec.decode(json));
    }

    /**
     * The purchase payment's wire shape after engine {@code c4e7869} (BW2): {@code payment} is no
     * longer the bare worker map but an {@code engine.command.Payment} <em>object</em> with two
     * map-valued components, {@code workers} and {@code tokens} — each still an array of
     * {@code {"key":…,"value":…}} entries, since {@code Payment} is a plain record and not a sealed
     * variant (so it carries no {@code @kind} either). Clients that used to send
     * {@code "payment": [...]} must now send {@code "payment": {"workers": [...], "tokens": []}}.
     */
    @Test
    void purchasePaymentEncodesAsAnObjectWithWorkerAndTokenEntryArrays() {
        Command command = new Command.BuildWorkers(PLAYER, ORDER, 3, PAYMENT, false);
        ObjectNode json = CommandCodec.encode(command);
        JsonNode payment = json.get("payment");
        assertTrue(payment.isObject(), "Payment is a record — it must encode as an object, not an array");
        assertTrue(!payment.has(OutboundJson.KIND_KEY), "Payment is not a sealed variant — no @kind tag");
        assertTrue(payment.get("workers").isArray(), "a Map must encode as an array of {key,value} entries");
        assertEquals(2, payment.get("workers").size());
        assertTrue(payment.get("workers").get(0).has("key") && payment.get("workers").get(0).has("value"));
        assertTrue(payment.get("tokens").isArray());
        assertEquals(0, payment.get("tokens").size(), "the base-game shape carries no resource tokens");
        assertEquals(command, CommandCodec.decode(json));
    }

    /**
     * The Brood War half of the same field ({@code RES-BW-105}): mineral/gas resource tokens
     * discarded alongside the worker assignment. The keys are {@code ResourceType} enum names, so
     * the entry array's {@code key} is a bare string rather than an id object — the one shape
     * difference from {@code workers}.
     */
    @Test
    void paymentCarriesResourceTokensBothWays() {
        Payment withTokens = new Payment(WORKER_ASSIGNMENT, Map.of(ResourceType.MINERAL, 2));
        Command command = new Command.BuildWorkers(PLAYER, ORDER, 3, withTokens, false);
        ObjectNode json = CommandCodec.encode(command);
        JsonNode tokens = json.get("payment").get("tokens");
        assertEquals(1, tokens.size());
        assertEquals("MINERAL", tokens.get(0).get("key").textValue());
        assertEquals(2, tokens.get(0).get("value").intValue());
        assertEquals(command, CommandCodec.decode(json));
    }

    /**
     * The pre-BW2 shape is REFUSED, not silently coerced — {@link IdCodec#decodeRecordObject}
     * rejects a bare {@code "payment": [...]} array outright ({@link DecodeError} → HTTP 400)
     * rather than reading it as the {@code workers} half and paying with an empty token map. That
     * is the whole reason BW2 counts as a breaking wire change instead of an additive one: a
     * client that has not absorbed {@code engine.command.Payment} cannot submit a build or a
     * purchase AT ALL, and finds out loudly. Both UI clients were sending the old shape until
     * this was caught.
     */
    @Test
    void aPreBw2BarePaymentArrayIsRejected() {
        ObjectNode json = CommandCodec.encode(new Command.BuildWorkers(PLAYER, ORDER, 3, PAYMENT, false));
        json.set("payment", json.get("payment").get("workers"));
        assertThrows(DecodeError.class, () -> CommandCodec.decode(json));
    }

    /**
     * {@link Command.UseStartOfBattleAbility} (M9.5) combines a {@code CardId} scalar-id field
     * ({@code ability}) with the same {@code engine.command.Payment} shape {@code
     * BuildWorkers}/{@code PurchaseBuildingOrModule} already exercise — both decode through the
     * fully generic {@link IdCodec} reconstructor with no new code, which this pins explicitly.
     */
    @Test
    void useStartOfBattleAbilityEncodesAbilityIdAndPayment() {
        Command.UseStartOfBattleAbility command =
                new Command.UseStartOfBattleAbility(PLAYER, ORDER, new CardId(20), PAYMENT);
        ObjectNode json = CommandCodec.encode(command);
        assertEquals(20, json.get("ability").intValue(), "CardId is a scalar-unwrap id");
        assertTrue(json.get("payment").get("workers").isArray(),
                "a Map must encode as an array of {key,value} entries");
        assertEquals(2, json.get("payment").get("workers").size());
        assertEquals(command, CommandCodec.decode(json));
    }

    /** {@link Command.UseConsume}'s {@code Optional<UnitId>} field round-trips both present and empty. */
    @Test
    void useConsumeOptionalUnitToDestroyRoundTrips() {
        Command.UseConsume withUnit =
                new Command.UseConsume(PLAYER, ORDER, new CardId(21), Optional.of(new UnitId(PLAYER, UNIT_DEF, 7)));
        ObjectNode withUnitJson = CommandCodec.encode(withUnit);
        assertTrue(withUnitJson.get("unitToDestroy").isObject(), "a present composite-id Optional encodes as an object");
        assertEquals(withUnit, CommandCodec.decode(withUnitJson));

        Command.UseConsume withoutUnit = new Command.UseConsume(PLAYER, ORDER, new CardId(21), Optional.empty());
        ObjectNode withoutUnitJson = CommandCodec.encode(withoutUnit);
        assertTrue(withoutUnitJson.get("unitToDestroy").isNull(),
                "an empty Optional must encode as present-but-null, never omitted");
        assertEquals(withoutUnit, CommandCodec.decode(withoutUnitJson));
    }

    @Test
    void upgradeUsesKindWhileCommandUsesType() {
        Command command = new Command.PurchaseBuildingOrModule(PLAYER, ORDER,
                new Command.PurchaseBuildingOrModule.Upgrade.Building(new BuildingDefId("terran_barracks")), PAYMENT,
                false);
        ObjectNode json = CommandCodec.encode(command);
        assertEquals("PurchaseBuildingOrModule", json.get(CommandCodec.TYPE_KEY).textValue());
        assertEquals("Building", json.get("upgrade").get(OutboundJson.KIND_KEY).textValue(),
                "a nested sealed union uses \"@kind\", not \"@type\"");
    }

    /**
     * The M11 PCollections gap (00-prerequisites-server-and-engine-pin.md §2.3): {@link
     * Command.PlayEventCard}'s {@code cards} is a {@code PVector<EventCardId>}, not a {@code
     * java.util.List}. Before the {@link IdCodec} fix, decoding this threw {@code
     * IllegalArgumentException} at the canonical-constructor call (a 500), because the generic
     * {@code Collection} branch built a plain {@code ArrayList} for it. Two cards plus a resolution
     * for one of them (a {@link EventCardResolution.GainUnitsChoice}) also exercises the nested
     * {@code Map<EventCardId, EventCardResolution>} field and the sealed-union nesting inside it.
     */
    @Test
    void playEventCardWithTwoCardsAndGainUnitsChoiceRoundTrips() {
        EventCardId first = new EventCardId(50);
        EventCardId second = new EventCardId(51);
        EventCardResolution.GainUnitsChoice resolution = new EventCardResolution.GainUnitsChoice(1, PLANET, 0);
        Command.PlayEventCard command = new Command.PlayEventCard(
                PLAYER, TreePVector.from(List.of(first, second)), Map.of(first, resolution));

        ObjectNode json = CommandCodec.encode(command);
        assertTrue(json.get("cards").isArray(), "a PVector must encode as a JSON array, same as a List");
        assertEquals(2, json.get("cards").size());
        assertTrue(json.get("resolutions").isArray(), "the resolutions Map must encode as an array of entries");

        Command decoded = CommandCodec.decode(json);
        assertEquals(command, decoded, "PlayEventCard must round-trip unchanged");
        assertTrue(decoded instanceof Command.PlayEventCard back && back.cards() instanceof PVector<EventCardId>,
                "the decoded cards field must actually be a PVector, not merely equal() to one");
    }

    /** Clients and journals from before {@code GainUnitsChoice.destroyed} leave it out: nothing is destroyed. */
    @Test
    void aGainUnitsChoiceReadsWithAndWithoutTheUnitsDestroyed() {
        EventCardId card = new EventCardId(50);
        Command.PlayEventCard replacing = new Command.PlayEventCard(PLAYER, card, new EventCardResolution.GainUnitsChoice(
                1, PLANET, 0, HashTreePSet.singleton(new UnitId(PLAYER, new UnitDefId("protoss_zealot"), 0))));
        assertEquals(replacing, CommandCodec.decode(CommandCodec.encode(replacing)));

        Command.PlayEventCard plain = new Command.PlayEventCard(PLAYER, card, new EventCardResolution.GainUnitsChoice(1, PLANET, 0));
        ObjectNode older = CommandCodec.encode(plain);
        ((ObjectNode) older.get("resolutions").get(0).get("value")).remove("destroyed");
        assertEquals(plain, CommandCodec.decode(older));
    }

    /**
     * {@link EventCardResolution.RelocateUnitsChoice}'s {@code units} is a {@code PVector<UnitId>} —
     * the second PCollections-typed field the M11 fix covers, and the one that exercises the
     * nested-sealed-union decode path ({@code EventCardResolution} inside {@code PlayEventCard}) at
     * the same time as the other container kind used by {@code PlayEventCard.cards} itself.
     */
    @Test
    void playEventCardWithRelocateUnitsChoiceRoundTrips() {
        UnitId firstUnit = new UnitId(PLAYER, UNIT_DEF, 11);
        UnitId secondUnit = new UnitId(PLAYER, UNIT_DEF, 12);
        EventCardId card = new EventCardId(52);
        EventCardResolution.RelocateUnitsChoice resolution = new EventCardResolution.RelocateUnitsChoice(
                TreePVector.from(List.of(firstUnit, secondUnit)), PLANET, 1);
        Command.PlayEventCard command = new Command.PlayEventCard(PLAYER, card, resolution);

        ObjectNode json = CommandCodec.encode(command);
        assertTrue(json.get("resolutions").get(0).get("value").get("units").isArray(),
                "the nested PVector<UnitId> must encode as a JSON array");
        assertEquals(command, CommandCodec.decode(json), "PlayEventCard/RelocateUnitsChoice must round-trip unchanged");
    }

    /**
     * {@link Command.UseSpecializedStrategy}'s {@code cards} is a {@code PSet<CardId>} — the
     * {@code PSet} half of the M11 PCollections fix, order-insensitive like {@code
     * Command.BuildUnit.destroys}'s plain {@code Set} but additionally exercising the {@code
     * PSet.class.isAssignableFrom} branch in {@code IdCodec.decodeParameterized}.
     */
    @Test
    void useSpecializedStrategyPSetRoundTripsOrderInsensitively() {
        CardId first = new CardId(60);
        CardId second = new CardId(61);
        PSet<CardId> cards = HashTreePSet.from(List.of(first, second));
        Command.UseSpecializedStrategy command =
                new Command.UseSpecializedStrategy(PLAYER, new EventCardId(53), cards);

        ObjectNode json = CommandCodec.encode(command);
        assertTrue(json.get("cards").isArray(), "a PSet must encode as a JSON array, same as a Set");
        assertEquals(2, json.get("cards").size());

        Command decoded = CommandCodec.decode(json);
        assertEquals(command, decoded, "a PSet round-trips regardless of iteration order");
        assertTrue(decoded instanceof Command.UseSpecializedStrategy back
                        && back.cards() instanceof PSet<CardId>,
                "the decoded cards field must actually be a PSet, not merely equal() to one");
    }

    /**
     * {@link EventCardResolution.GainConquestPointChoice} is the zero-component variant — the shape
     * most likely to trip a "records must have components" assumption in a hand-written decoder.
     * {@code IdCodec.decodeSealed}/{@code decodeRecordObject} need no special case for it: an empty
     * {@code RecordComponent[]} just means the allowed-fields set is the bare discriminator and the
     * constructor args array is empty. Verified here rather than assumed (00-prerequisites doc §2.4).
     */
    @Test
    void gainConquestPointChoiceZeroComponentRoundTrips() {
        Command.PlayEventCard command =
                new Command.PlayEventCard(PLAYER, new EventCardId(54), new EventCardResolution.GainConquestPointChoice());

        ObjectNode json = CommandCodec.encode(command);
        ObjectNode resolutionValue = (ObjectNode) json.get("resolutions").get(0).get("value");
        assertEquals("GainConquestPointChoice", resolutionValue.get(OutboundJson.KIND_KEY).textValue());
        assertEquals(1, resolutionValue.size(), "a zero-component record encodes as just the \"@kind\" discriminator");

        assertEquals(command, CommandCodec.decode(json), "the zero-component resolution must round-trip unchanged");
    }

    /**
     * {@link EventCardResolution.ReceiveResourceTokensAndFreeTechnologyChoice} (engine {@code
     * 5124302}, Encrypted Data Chip/Xel'Naga Artifact, BW11) — the first {@code EventCardResolution}
     * branch carrying an {@code Optional} of an enum. Empty it is present-but-null; present it is
     * the bare enum name.
     */
    @Test
    void receiveResourceTokensAndFreeTechnologyChoiceRoundTripsItsOptionalEnum() {
        Command.PlayEventCard chosen = new Command.PlayEventCard(PLAYER, new EventCardId(76),
                new EventCardResolution.ReceiveResourceTokensAndFreeTechnologyChoice(
                        Optional.of(ResourceType.GAS), true));
        ObjectNode json = CommandCodec.encode(chosen);
        JsonNode value = json.get("resolutions").get(0).get("value");
        assertEquals("ReceiveResourceTokensAndFreeTechnologyChoice", value.get(OutboundJson.KIND_KEY).textValue());
        assertEquals("GAS", value.get("chosenTokenType").textValue());
        assertEquals(chosen, CommandCodec.decode(json));

        Command.PlayEventCard unchosen = new Command.PlayEventCard(PLAYER, new EventCardId(77),
                new EventCardResolution.ReceiveResourceTokensAndFreeTechnologyChoice(Optional.empty(), false));
        ObjectNode unchosenJson = CommandCodec.encode(unchosen);
        assertTrue(unchosenJson.get("resolutions").get(0).get("value").get("chosenTokenType").isNull(),
                "an empty Optional is present-but-null");
        assertEquals(unchosen, CommandCodec.decode(unchosenJson));
    }

    /**
     * {@code UseDesperateMeasures} (rulesEngine #38, BW11) — a top-level Event-card command in the
     * Double Time mould, played on a revealed special (gold) order in place of {@code ExecuteOrder}.
     */
    @Test
    void useDesperateMeasuresRoundTrips() {
        assertRoundTrips(new Command.UseDesperateMeasures(
                PLAYER, new OrderId(PLAYER, OrderType.BUILD, true, 0), new EventCardId(73)));
    }

    /**
     * {@code UseSubtlePlanning} (rulesEngine #39, BW11) — a top-level Event-card command played
     * during the open Leadership choice to defer its holder's own choice.
     */
    @Test
    void useSubtlePlanningRoundTrips() {
        assertRoundTrips(new Command.UseSubtlePlanning(PLAYER, new EventCardId(80)));
    }

    /**
     * The two {@code EventCardResolution} branches engine {@code 6e614ce} added: Fortified
     * Position's {@code DefendOrderChoice(planet, areaIndex)} (#40) and Inspiring Leadership's
     * {@code ExecuteLeadershipCardChoice(card, placements)} (#42), whose nested plain record
     * {@code Placement} carries an {@code Optional<UnitId>} — present-but-null when empty, an id
     * object when present — and whose {@code PVector} may be empty.
     */
    @Test
    void theFortifiedPositionAndInspiringLeadershipResolutionsRoundTrip() {
        Command.PlayEventCard defend = new Command.PlayEventCard(PLAYER, new EventCardId(81),
                new EventCardResolution.DefendOrderChoice(PLANET, 1));
        ObjectNode defendJson = CommandCodec.encode(defend);
        JsonNode defendValue = defendJson.get("resolutions").get(0).get("value");
        assertEquals("DefendOrderChoice", defendValue.get(OutboundJson.KIND_KEY).textValue());
        assertEquals(defend, CommandCodec.decode(defendJson));

        LeadershipCardId stageTwo = new LeadershipCardId(Faction.MENGSK, Stage.II, 1);
        Command.PlayEventCard execute = new Command.PlayEventCard(PLAYER, new EventCardId(82),
                new EventCardResolution.ExecuteLeadershipCardChoice(stageTwo, TreePVector.from(List.of(
                        new EventCardResolution.ExecuteLeadershipCardChoice.Placement(PLANET, 0, Optional.empty()),
                        new EventCardResolution.ExecuteLeadershipCardChoice.Placement(PLANET, 1, Optional.of(UNIT))))));
        ObjectNode executeJson = CommandCodec.encode(execute);
        JsonNode placements = executeJson.get("resolutions").get(0).get("value").get("placements");
        assertTrue(placements.get(0).get("destroyedForFigure").isNull(), "an empty Optional is present-but-null");
        assertTrue(placements.get(1).get("destroyedForFigure").isObject(), "a UnitId encodes as an object");
        assertEquals(execute, CommandCodec.decode(executeJson));

        assertRoundTrips(new Command.PlayEventCard(PLAYER, new EventCardId(82),
                new EventCardResolution.ExecuteLeadershipCardChoice(stageTwo, TreePVector.empty())));
    }

    /**
     * Engine commit {@code b7d2bc8} ("PlacePlanet.Attachment's existing-planet side now printed,
     * not compass") renamed {@code Attachment}'s middle component {@code existingSide} → {@code
     * existingPlanetPrintedSide}. The codec is generic over record components (reflection-driven,
     * architecture.md §4.2), so it needed no production change to pick the new name up — but that
     * also means nothing previously pinned the wire shape by name, and a client still building the
     * pre-rename key (as {@code ui-console}'s manual composer did until it was fixed alongside
     * this) would round-trip through nothing: the field would simply never reach the server. This
     * pins the wire key by name so the next rename is caught here instead of by a 400 in the field.
     */
    @Test
    void placePlanetAttachmentEncodesTheRenamedExistingPlanetPrintedSideKey() {
        Command command = new Command.PlacePlanet(PLAYER, PLANET,
                Optional.of(new Command.PlacePlanet.Attachment(new PlanetId("Umoja"), Side.NORTH, Side.SOUTH)));
        ObjectNode json = CommandCodec.encode(command);
        ObjectNode attachment = (ObjectNode) json.get("attachment");
        assertTrue(attachment.has("existingPlanetPrintedSide"),
                "the wire key must be the renamed existingPlanetPrintedSide");
        assertEquals("NORTH", attachment.get("existingPlanetPrintedSide").textValue());
        assertTrue(!attachment.has("existingSide"), "the pre-rename existingSide key must not appear on the wire");
    }

    /** Same shape as above, exercised through {@code decode} — the direction a real client uses. */
    @Test
    void placePlanetAttachmentDecodesTheRenamedExistingPlanetPrintedSideKey() {
        Command decoded = CommandCodec.decode(
                "{\"@type\":\"PlacePlanet\",\"player\":\"player1\",\"planet\":\"Chau Sara\","
                        + "\"attachment\":{\"existingPlanet\":\"Umoja\",\"existingPlanetPrintedSide\":\"NORTH\","
                        + "\"newPlanetPrintedSide\":\"SOUTH\"}}");
        assertEquals(
                new Command.PlacePlanet(PLAYER, PLANET,
                        Optional.of(new Command.PlacePlanet.Attachment(new PlanetId("Umoja"), Side.NORTH, Side.SOUTH))),
                decoded);
    }

    /**
     * The strict codec's other half of the same story: a client still sending the pre-rename
     * {@code existingSide} key — exactly what {@code ui-console}'s composer built before its own
     * catch-up — is refused outright (missing required {@code existingPlanetPrintedSide}, plus an
     * unrecognized extra field), never silently accepted with a null/derived side.
     */
    @Test
    void placePlanetAttachmentWithThePreRenameExistingSideKeyIsRejected() {
        assertThrows(DecodeError.class, () -> CommandCodec.decode(
                "{\"@type\":\"PlacePlanet\",\"player\":\"player1\",\"planet\":\"Chau Sara\","
                        + "\"attachment\":{\"existingPlanet\":\"Umoja\",\"existingSide\":\"NORTH\","
                        + "\"newPlanetPrintedSide\":\"SOUTH\"}}"));
    }

    @Test
    void unknownTypeIsRejected() {
        assertThrows(DecodeError.class, () -> CommandCodec.decode("{\"@type\":\"NoSuchCommand\",\"player\":\"p\"}"));
    }

    @Test
    void missingTypeIsRejected() {
        assertThrows(DecodeError.class, () -> CommandCodec.decode("{\"player\":\"player1\"}"));
    }

    @Test
    void missingFieldIsRejected() {
        // DeclineEventCards needs a "player"; omitting it must fail, never construct a partial command.
        assertThrows(DecodeError.class, () -> CommandCodec.decode("{\"@type\":\"DeclineEventCards\"}"));
    }

    @Test
    void extraFieldIsRejected() {
        assertThrows(DecodeError.class, () -> CommandCodec.decode(
                "{\"@type\":\"DeclineEventCards\",\"player\":\"player1\",\"bogus\":true}"));
    }

    // ── Brood War (engine BW1-BW10, `.engine-ref` 70a79f8 -> 0e05081) ─────────────────────────
    //
    // The 33 new commands needed no codec code at all — CodecContractTest already proves the
    // registry covers every one of them. What is worth pinning here is the handful of genuinely
    // NEW field *shapes* they reach through, because those are the places where "the generic
    // reconstructor already handles it" is a claim rather than an observation.

    private static final LeadershipCardId LEADERSHIP_CARD = new LeadershipCardId(Faction.MENGSK, Stage.I, 3);

    /**
     * {@code LeadershipCardId(Faction, Stage, int)} is a <em>composite</em> id — three components,
     * so the scalar-unwrap rule does not apply and it stays a structured object with its enum
     * components as names. Same class as {@code OrderId}, which the base game already exercises.
     */
    @Test
    void chooseLeadershipCardEncodesTheCompositeCardIdAsAnObject() {
        Command command = new Command.ChooseLeadershipCard(PLAYER, LEADERSHIP_CARD);
        ObjectNode json = CommandCodec.encode(command);
        JsonNode card = json.get("card");
        assertTrue(card.isObject(), "a three-component id must stay structured");
        assertEquals("MENGSK", card.get("faction").textValue());
        assertEquals("I", card.get("stage").textValue());
        assertEquals(3, card.get("index").intValue());
        assertTrue(json.get("resolution").isNull(), "an empty Optional is present-but-null");
        assertEquals(command, CommandCodec.decode(json));
    }

    /**
     * {@code Optional<LeadershipCardResolution>} — an optional NESTED SEALED UNION, the first on
     * the inbound surface. Present, it must carry {@code @kind}; the inner {@code
     * Optional<PVector<PlanetDefId>>} exercises an Optional wrapping a pcollection, which
     * {@code IdCodec.decodeParameterized} reaches only by recursing Optional -> PVector.
     */
    @Test
    void chooseLeadershipCardCarriesAnOptionalNestedSealedResolution() {
        LeadershipCardResolution resolution =
                new LeadershipCardResolution.SelectsStartingPlanetsAndReassignsFirstPlayer(
                        Optional.of(TreePVector.from(List.of(new PlanetDefId("chau_sara")))),
                        Optional.of(new PlayerId("player2")));
        Command command = new Command.ChooseLeadershipCard(PLAYER, LEADERSHIP_CARD, Optional.of(resolution));
        ObjectNode json = CommandCodec.encode(command);
        assertEquals("SelectsStartingPlanetsAndReassignsFirstPlayer",
                json.get("resolution").get(OutboundJson.KIND_KEY).textValue());
        assertEquals(command, CommandCodec.decode(json));
    }

    /** The other {@code LeadershipCardResolution} branch: a {@code Map<ResourceType, Integer>}. */
    @Test
    void chooseRegroupingResourceTokensEncodesAResourceTypeKeyedMap() {
        Command command = new Command.ChooseRegroupingResourceTokens(PLAYER, Map.of(ResourceType.GAS, 1));
        ObjectNode json = CommandCodec.encode(command);
        assertEquals("GAS", json.get("tokens").get(0).get("key").textValue());
        assertEquals(command, CommandCodec.decode(json));
    }

    /** {@code HeroRetaliationTarget} — a top-level inbound sealed union over three id kinds. */
    @Test
    void chooseHeroRetaliationTargetRoundTripsEverySealedBranch() {
        assertRoundTrips(new Command.ChooseHeroRetaliationTarget(
                PLAYER, new HeroRetaliationTarget.DestroyUnit(new UnitId(PLAYER, UNIT_DEF, 4))));
        assertRoundTrips(new Command.ChooseHeroRetaliationTarget(
                PLAYER, new HeroRetaliationTarget.DestroyBase(new BaseId(PLAYER, 1))));
        assertRoundTrips(new Command.ChooseHeroRetaliationTarget(
                PLAYER,
                new HeroRetaliationTarget.DestroyInstallation(
                        new InstallationId(PLAYER, new InstallationDefId("zerg_overmind"), 0))));
    }

    /**
     * {@code CollateralDamageChoice}'s three branches are all <em>component-less</em> records. A
     * zero-component sealed variant encodes as an object carrying nothing but its {@code @kind} —
     * the degenerate case of the union rule, and the one most likely to be mis-handled as a bare
     * string by a hand-written codec.
     */
    @Test
    void collateralDamageChoiceEncodesComponentlessVariantsAsKindOnlyObjects() {
        Command command = new Command.ChooseCollateralDamageTarget(
                PLAYER, ORDER, 0, new CollateralDamageChoice.DestroyAllWorkers());
        ObjectNode json = CommandCodec.encode(command);
        JsonNode choice = json.get("choice");
        assertTrue(choice.isObject());
        assertEquals("DestroyAllWorkers", choice.get(OutboundJson.KIND_KEY).textValue());
        assertEquals(1, choice.size(), "a component-less variant carries the @kind tag and nothing else");
        assertEquals(command, CommandCodec.decode(json));
        assertRoundTrips(new Command.ChooseCollateralDamageTarget(
                PLAYER, ORDER, 1, new CollateralDamageChoice.DestroyBase()));
        assertRoundTrips(new Command.ChooseCollateralDamageTarget(
                PLAYER, ORDER, 2, new CollateralDamageChoice.DestroyInstallation()));
    }

    /**
     * {@code ExecuteOrder} grew two Star-order fields (engine {@code 392adb7}, D13). The two-arg
     * convenience constructor is what every non-Star call site uses, and it must still produce the
     * documented present-but-null / false wire shape rather than omitting the fields.
     */
    @Test
    void executeOrderCarriesTheStarOrderChoiceFieldsEvenWhenUnused() {
        ObjectNode ordinary = CommandCodec.encode(new Command.ExecuteOrder(PLAYER, ORDER));
        assertTrue(ordinary.get("starEffectiveType").isNull(), "an empty Optional is present-but-null");
        assertEquals(false, ordinary.get("starTreatAsSpecial").booleanValue());
        assertEquals(new Command.ExecuteOrder(PLAYER, ORDER), CommandCodec.decode(ordinary));

        Command star = new Command.ExecuteOrder(
                PLAYER, new OrderId(PLAYER, OrderType.STAR, false, 0), Optional.of(OrderType.BUILD), true);
        ObjectNode starJson = CommandCodec.encode(star);
        assertEquals("BUILD", starJson.get("starEffectiveType").textValue());
        assertEquals(star, CommandCodec.decode(starJson));
    }

    /** {@code TransportUnit} grew {@code useOffensiveModule} (engine {@code 8584c0f}, BW7.3). */
    @Test
    void transportUnitCarriesTheOffensiveModuleFlag() {
        ObjectNode json = CommandCodec.encode(new Command.TransportUnit(PLAYER, ORDER, UNIT, ROUTE, 1, true));
        assertEquals(true, json.get("useOffensiveModule").booleanValue());
        assertEquals(new Command.TransportUnit(PLAYER, ORDER, UNIT, ROUTE, 1, true), CommandCodec.decode(json));
        // The five-arg convenience constructor still round-trips, with the flag explicitly false.
        assertRoundTrips(new Command.TransportUnit(PLAYER, ORDER, UNIT, ROUTE, 1));
    }

    /** {@code GuardTokenId(PlayerId, int)} — another composite id, structurally like {@code BaseId}. */
    @Test
    void useGuardTokenEncodesTheCompositeGuardTokenId() {
        Command command = new Command.UseGuardToken(PLAYER, ORDER, new GuardTokenId(PLAYER, 2));
        ObjectNode json = CommandCodec.encode(command);
        assertEquals("player1", json.get("token").get("owner").textValue());
        assertEquals(2, json.get("token").get("index").intValue());
        assertEquals(command, CommandCodec.decode(json));
    }

    /**
     * {@code UndepleteResourceCards.cards} is a {@code PSet<ResourceCardId.AreaResourceCardId>} —
     * a pcollection of a <em>concrete</em> sealed-union branch rather than of the union itself, so
     * its elements carry no {@code @kind} and must decode straight into the branch record.
     */
    @Test
    void undepleteResourceCardsRoundTripsASetOfConcreteAreaResourceCardIds() {
        assertRoundTrips(new Command.UndepleteResourceCards(
                PLAYER,
                HashTreePSet.from(List.of(
                        new ResourceCardId.AreaResourceCardId(PLANET, 1),
                        new ResourceCardId.AreaResourceCardId(PLANET, 2)))));
        // The documented decline convention for this command is the empty set, not a sibling
        // command — so the empty case has to survive the round trip too.
        assertRoundTrips(new Command.UndepleteResourceCards(PLAYER, HashTreePSet.empty()));
    }

    /** The optional rules' two commands (Disposable Special Orders, Survival). */
    @Test
    void optionalRuleCommandsRoundTrip() {
        assertRoundTrips(new Command.ExecuteOrderRemovingToken(PLAYER, new OrderId(PLAYER, OrderType.BUILD, true, 0)));
        assertRoundTrips(new Command.TakeOwedResourceTokens(
                PLAYER, Map.of(ResourceType.MINERAL, 2, ResourceType.GAS, 1)));
    }

    @Test
    void forfeitRoundTrips() {
        assertRoundTrips(new Command.Forfeit(PLAYER));
    }

    @Test
    void undoRoundTrips() {
        assertRoundTrips(new Command.Undo(PLAYER));
    }

    @Test
    void moveFactionChoiceRoundTrips() {
        assertRoundTrips(new Command.MoveFactionChoice(PLAYER, true));
    }

    @Test
    void scenarioCommandsRoundTrip() {
        OrderId order = new OrderId(PLAYER, OrderType.MOBILIZE, false, 0);
        assertRoundTrips(new Command.PickUpScenarioItem(
                PLAYER, order, ScenarioItem.URAJ_CRYSTAL, new UnitId(PLAYER, UNIT_DEF, 1)));
        assertRoundTrips(new Command.ChooseScenarioEventCards(PLAYER, Set.of(new EventCardId(3), new EventCardId(8))));
        assertRoundTrips(new Command.RepairBunker(PLAYER, order, new CardId(5),
                new Payment(Map.of(), Map.of(ResourceType.GAS, 1))));
    }

    /** {@code PlaceHero}'s {@code Optional<UnitId>} (HERO-BW-050's destroy-to-free-a-figure case). */
    @Test
    void placeHeroRoundTripsTheOptionalDestroyedFigure() {
        assertRoundTrips(new Command.PlaceHero(PLAYER, LEADERSHIP_CARD, PLANET, 1, Optional.empty()));
        assertRoundTrips(new Command.PlaceHero(
                PLAYER, LEADERSHIP_CARD, PLANET, 1, Optional.of(new UnitId(PLAYER, UNIT_DEF, 9))));
    }

    /** The Leadership-card build destination: a purchase command keyed by card rather than area. */
    @Test
    void buildUnitOntoLeadershipCardRoundTrips() {
        assertRoundTrips(
                new Command.BuildUnitOntoLeadershipCard(PLAYER, ORDER, UNIT_DEF, LEADERSHIP_CARD, PAYMENT, false));
    }

    /** The Defend order's four commands (BW6) — no new shapes, but the whole sub-flow pinned once. */
    @Test
    void theDefendOrderCommandsRoundTrip() {
        assertRoundTrips(new Command.UseDefendOrder(PLAYER, PLANET, 2));
        assertRoundTrips(new Command.MoveUnitForDefend(PLAYER, UNIT));
        assertRoundTrips(new Command.TransportUnitForDefend(PLAYER, UNIT, ROUTE));
        assertRoundTrips(new Command.PassDefendMoveUnits(PLAYER));
    }

    /** The unit-set reaction commands (Covert Operations, Conclave Fleet, Warp Gate). */
    @Test
    void theLeadershipCardUnitSetCommandsRoundTrip() {
        PSet<UnitId> units = HashTreePSet.from(List.of(new UnitId(PLAYER, UNIT_DEF, 1), new UnitId(PLAYER, UNIT_DEF, 2)));
        assertRoundTrips(new Command.MoveUnitsFromLeadershipCard(PLAYER, ORDER, units, 0));
        assertRoundTrips(new Command.UseConclaveFleetReaction(PLAYER, units, PLANET, 1));
        assertRoundTrips(new Command.UseWarpGateRelocation(PLAYER, units, PLANET, 1));
        assertRoundTrips(new Command.DeclineWarpGateRelocation(PLAYER));
    }

    /**
     * The player-only commands the Brood War arc added. Individually trivial; collectively they
     * are half the new surface, and a registry typo in any of them would only show up here.
     */
    @Test
    void thePlayerOnlyBroodWarCommandsRoundTrip() {
        assertRoundTrips(new Command.DeclineOrderRevealReaction(PLAYER));
        assertRoundTrips(new Command.UseMaelstromReaction(PLAYER, new CardId(31)));
        assertRoundTrips(new Command.DeclineHeroRespawn(PLAYER));
        assertRoundTrips(new Command.DeclineHeroRetaliation(PLAYER));
        assertRoundTrips(new Command.ResearchFreeHeroTechnology(PLAYER));
        assertRoundTrips(new Command.DeclineFreeHeroTechnology(PLAYER));
        assertRoundTrips(new Command.SearchCombatDeck(PLAYER, new CardId(32)));
        assertRoundTrips(new Command.RespawnHero(PLAYER, PLANET, 0, Optional.empty()));
        assertRoundTrips(new Command.PlaceInstallation(PLAYER, PLANET, 0));
    }

    /** The new combat-keyword commands (BW8/BW9) and the Defensive module's swap (BW7.1). */
    @Test
    void theNewCombatKeywordCommandsRoundTrip() {
        assertRoundTrips(new Command.UseDefensiveModule(
                PLAYER, ORDER, UNIT, new UnitId(PLAYER, UNIT_DEF, 5)));
        assertRoundTrips(new Command.ChooseForcedDestroyTarget(PLAYER, ORDER, 0, UNIT));
        assertRoundTrips(new Command.ChooseStartOfBattleForcedDestroyTarget(PLAYER, ORDER, UNIT));
        assertRoundTrips(new Command.UseRecharge(PLAYER, ORDER, 0));
        assertRoundTrips(new Command.DeclineRecharge(PLAYER, ORDER, 0));
        assertRoundTrips(new Command.UseInfestCommandCenterSwap(PLAYER, ORDER, new BaseId(PLAYER, 0)));
        assertRoundTrips(new Command.DeclineInfestCommandCenterSwap(PLAYER, ORDER));
        assertRoundTrips(new Command.UseHeroStartOfBattleAbility(PLAYER, ORDER, UNIT));
    }

    /**
     * BW10.11-BW10.13 (Make Do With Little, Tactical Mastery, Khala Devotee) — engine {@code
     * 1af0191} -> {@code 58b31f1}. No new id or container shape among them; pinned so a registry
     * typo in any one shows up here rather than as a client's 400.
     */
    @Test
    void theBw10LeadershipCardCommandsRoundTrip() {
        OrderId build = new OrderId(PLAYER, OrderType.BUILD, false, 1);
        assertRoundTrips(new Command.BuildFreeWorker(PLAYER, build));
        assertRoundTrips(new Command.BuildFreeTransport(PLAYER, build, ROUTE));
        assertRoundTrips(new Command.PlaceConquestPointToken(PLAYER, PLANET, 2));
        assertRoundTrips(new Command.RotateOrderStack(PLAYER, PLANET));
        assertRoundTrips(new Command.DeclineOrderStackRotation(PLAYER));
    }

    /**
     * The Stage III Leadership cards' commands (BW11, Terran and Protoss). {@code
     * RetreatFromPsiDisruptor} carries a {@code List<UnitId>} and {@code UseReturnToAiur} two
     * {@code Set}s of different id kinds — including the empty set its "nothing destroyed first"
     * case sends.
     */
    @Test
    void theStageThreeLeadershipCardCommandsRoundTrip() {
        assertRoundTrips(new Command.PlaceFreeLeadershipUnit(PLAYER, UNIT_DEF, PLANET, 1));
        assertRoundTrips(new Command.ChoosePsiDisruptorPlanet(PLAYER, PLANET));
        assertRoundTrips(new Command.RetreatFromPsiDisruptor(
                PLAYER, List.of(UNIT, new UnitId(PLAYER, UNIT_DEF, 1)), ROUTE, 0));
        assertRoundTrips(new Command.UseReturnToAiur(
                PLAYER, Set.of(new TransportId(PLAYER, 0)), Set.of(ROUTE, new RouteId(6))));
        assertRoundTrips(new Command.UseReturnToAiur(PLAYER, Set.of(), Set.of(ROUTE)));
        assertRoundTrips(new Command.UseUltimateSacrifice(PLAYER, UNIT, 0));
        assertRoundTrips(new Command.DeclineBonusOrderPlacement(PLAYER));
    }

    /**
     * The two {@code LeadershipCardResolution} branches the Zerg Stage III cards added (engine
     * {@code 5668de1}): {@code DestroysTransports(PSet<TransportId>)} (The Swarm Flies) and {@code
     * ChoosesPlanet(PlanetId)} (Subtle Influence, Teeming Spawn). Both ride inside {@code
     * ChooseLeadershipCard.resolution}'s {@code Optional} and must carry their {@code @kind}; the
     * second is a single-scalar <em>sealed</em> record, so it must stay an object rather than
     * collapsing to a bare planet id the way a plain id would.
     */
    @Test
    void chooseLeadershipCardCarriesTheStageThreeResolutionBranches() {
        Command destroys = new Command.ChooseLeadershipCard(PLAYER, LEADERSHIP_CARD, Optional.of(
                new LeadershipCardResolution.DestroysTransports(
                        HashTreePSet.from(List.of(new TransportId(new PlayerId("player2"), 1))))));
        ObjectNode destroysJson = CommandCodec.encode(destroys);
        assertEquals("DestroysTransports", destroysJson.get("resolution").get(OutboundJson.KIND_KEY).textValue());
        assertEquals(destroys, CommandCodec.decode(destroysJson));

        Command chooses = new Command.ChooseLeadershipCard(PLAYER, LEADERSHIP_CARD, Optional.of(
                new LeadershipCardResolution.ChoosesPlanet(PLANET)));
        ObjectNode choosesJson = CommandCodec.encode(chooses);
        JsonNode resolution = choosesJson.get("resolution");
        assertTrue(resolution.isObject(), "a sealed single-scalar variant stays an object");
        assertEquals("ChoosesPlanet", resolution.get(OutboundJson.KIND_KEY).textValue());
        assertEquals("Chau Sara", resolution.get("planet").textValue());
        assertEquals(chooses, CommandCodec.decode(choosesJson));
    }

    @Test
    void malformedJsonIsRejected() {
        assertThrows(DecodeError.class, () -> CommandCodec.decode("{ this is not json"));
    }

    @Test
    void wrongScalarTypeIsRejected() {
        // ChooseFaction.faction must be an enum name; a number is not well-formed.
        assertThrows(DecodeError.class, () -> CommandCodec.decode(
                "{\"@type\":\"ChooseFaction\",\"player\":\"player1\",\"faction\":42}"));
    }

    @Test
    void unparseableIdIsRejected() {
        // CardId expects an integer scalar; an object is malformed.
        assertThrows(DecodeError.class, () -> CommandCodec.decode(
                "{\"@type\":\"PlayEventCard\",\"player\":\"player1\",\"card\":{\"index\":1}}"));
    }
}
