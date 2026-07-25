package scboardgame.server.codec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.ObjectNode;
import engine.catalog.BuildingDefId;
import engine.catalog.Faction;
import engine.catalog.ModuleDefId;
import engine.catalog.Race;
import engine.catalog.Side;
import engine.catalog.UnitDefId;
import engine.command.Command;
import engine.state.BaseId;
import engine.state.CardId;
import engine.state.CombatCardSlot;
import engine.state.EventCardId;
import engine.state.ModuleType;
import engine.state.OrderId;
import engine.state.OrderType;
import engine.state.PlanetId;
import engine.state.PlayerId;
import engine.state.ResourceCardId;
import engine.state.RouteEndpoint;
import engine.state.RouteId;
import engine.state.TransportId;
import engine.state.UnitId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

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
    private static final Map<ResourceCardId, Integer> PAYMENT = Map.of(
            new ResourceCardId.AreaResourceCardId(PLANET, 2), 1,
            new ResourceCardId.PermanentResourceId(PLAYER, 3), 2);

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
        // Planning.
        assertRoundTrips(new Command.PlaceOrder(PLAYER, OrderType.BUILD, PLANET));
        // Execution.
        assertRoundTrips(new Command.RevealOrder(PLAYER, ORDER));
        assertRoundTrips(new Command.ExecuteOrder(PLAYER, ORDER));
        assertRoundTrips(new Command.TakeEventCardOption(PLAYER, ORDER));
        assertRoundTrips(new Command.PassBuildStep(PLAYER, ORDER));
        // Build.
        assertRoundTrips(new Command.BuildWorkers(PLAYER, ORDER, 3, PAYMENT));
        assertRoundTrips(new Command.BuildTransport(PLAYER, ORDER, ROUTE, PAYMENT));
        assertRoundTrips(new Command.BuildUnit(PLAYER, ORDER, UNIT_DEF, 2, PAYMENT, Set.of()));
        assertRoundTrips(new Command.BuildBase(PLAYER, ORDER, 2, PAYMENT));
        assertRoundTrips(new Command.PurchaseBuildingOrModule(PLAYER, ORDER,
                new Command.PurchaseBuildingOrModule.Upgrade.Building(new BuildingDefId("terran_barracks")), PAYMENT));
        assertRoundTrips(new Command.PurchaseBuildingOrModule(PLAYER, ORDER,
                new Command.PurchaseBuildingOrModule.Upgrade.Module(new ModuleDefId(Race.TERRAN, ModuleType.SUPPLY)),
                PAYMENT));
        // Mobilize.
        assertRoundTrips(new Command.MoveUnit(PLAYER, ORDER, new UnitId(UNIT_DEF, 3), 4));
        assertRoundTrips(new Command.TransportUnit(PLAYER, ORDER, new UnitId(UNIT_DEF, 3), ROUTE, 4));
        assertRoundTrips(new Command.LiftBase(PLAYER, ORDER, new BaseId(PLAYER, 1), 4));
        assertRoundTrips(new Command.PassMobilizeStep(PLAYER, ORDER));
        // Voluntary destruction.
        assertRoundTrips(new Command.DestroyUnit(PLAYER, new UnitId(UNIT_DEF, 3)));
        assertRoundTrips(new Command.DestroyBase(PLAYER, new BaseId(PLAYER, 1)));
        assertRoundTrips(new Command.DestroyTransport(PLAYER, new TransportId(PLAYER, 2)));
        // Regrouping.
        assertRoundTrips(new Command.PlayEventCard(PLAYER, new EventCardId(9)));
        assertRoundTrips(new Command.DeclineEventCards(PLAYER));
        assertRoundTrips(new Command.DiscardCombatCards(PLAYER, Set.of(new CardId(7), new CardId(8))));
        // Combat (BATTLE-*/M8).
        assertRoundTrips(new Command.PairSkirmish(PLAYER, ORDER, new UnitId(UNIT_DEF, 3), new UnitId(UNIT_DEF, 4)));
        assertRoundTrips(new Command.UnpairSkirmish(PLAYER, ORDER, 0));
        assertRoundTrips(new Command.ConfirmArrangement(PLAYER, ORDER));
        assertRoundTrips(new Command.AssignSupport(PLAYER, ORDER, new UnitId(UNIT_DEF, 5), 1));
        assertRoundTrips(new Command.UnassignSupport(PLAYER, ORDER, new UnitId(UNIT_DEF, 5)));
        assertRoundTrips(new Command.ConfirmSupport(PLAYER, ORDER));
        assertRoundTrips(new Command.PlaceStandardCard(PLAYER, ORDER, 0, new CardId(11)));
        assertRoundTrips(new Command.PlaceReinforcementCard(PLAYER, ORDER, 0, new CardId(12)));
        assertRoundTrips(new Command.PlaceCombatCardFromDeck(PLAYER, ORDER, 0));
        assertRoundTrips(new Command.UnplaceCombatCard(PLAYER, ORDER, 0, CombatCardSlot.STANDARD));
        assertRoundTrips(new Command.UnplaceCombatCard(PLAYER, ORDER, 0, CombatCardSlot.REINFORCEMENT));
        assertRoundTrips(new Command.ConfirmCardPlacement(PLAYER, ORDER));
        assertRoundTrips(new Command.ResolveSkirmish(PLAYER, ORDER, 0));
        assertRoundTrips(new Command.ChooseSkirmishTarget(PLAYER, ORDER, 0, new UnitId(UNIT_DEF, 6)));
        assertRoundTrips(new Command.Retreat(
                PLAYER, ORDER, List.of(new UnitId(UNIT_DEF, 3), new UnitId(UNIT_DEF, 4)), Optional.of(ROUTE), 2));
        assertRoundTrips(new Command.Retreat(PLAYER, ORDER, List.of(new UnitId(UNIT_DEF, 3)), Optional.empty(), 1));
        // Combat abilities (M9).
        assertRoundTrips(new Command.UseStartOfBattleAbility(PLAYER, ORDER, new CardId(20), PAYMENT));
        assertRoundTrips(new Command.UseConsume(PLAYER, ORDER, new CardId(21), Optional.of(new UnitId(UNIT_DEF, 7))));
        assertRoundTrips(new Command.UseConsume(PLAYER, ORDER, new CardId(21), Optional.empty()));
        assertRoundTrips(new Command.PassStartOfBattleAbilities(PLAYER, ORDER));
        assertRoundTrips(new Command.ChooseEndOfDestroyUnitsCasualty(PLAYER, ORDER, 0, new UnitId(UNIT_DEF, 8)));
        assertRoundTrips(new Command.WithdrawCloakedUnit(PLAYER, ORDER, 0, 3));
        assertRoundTrips(new Command.DeclineCloakWithdrawal(PLAYER, ORDER, 0));
        assertRoundTrips(new Command.UseRecall(PLAYER, ORDER, new UnitId(UNIT_DEF, 9), 2));
        assertRoundTrips(new Command.ChooseSplashCasualty(PLAYER, ORDER, new UnitId(UNIT_DEF, 10)));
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
        UnitId first = new UnitId(UNIT_DEF, 1);
        UnitId second = new UnitId(UNIT_DEF, 2);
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
        UnitId first = new UnitId(UNIT_DEF, 3);
        UnitId second = new UnitId(UNIT_DEF, 4);
        Command.BuildUnit withDestroys =
                new Command.BuildUnit(PLAYER, ORDER, UNIT_DEF, 2, PAYMENT, Set.of(first, second));
        ObjectNode json = CommandCodec.encode(withDestroys);
        assertTrue(json.get("destroys").isArray(), "a Set must encode as a JSON array");
        assertEquals(2, json.get("destroys").size());
        assertEquals(withDestroys, CommandCodec.decode(json), "a Set round-trips regardless of iteration order");

        Command.BuildUnit noDestroys = new Command.BuildUnit(PLAYER, ORDER, UNIT_DEF, 2, PAYMENT, Set.of());
        ObjectNode noDestroysJson = CommandCodec.encode(noDestroys);
        assertTrue(noDestroysJson.get("destroys").isArray(), "an empty Set must still encode as a JSON array");
        assertEquals(0, noDestroysJson.get("destroys").size());
        assertEquals(noDestroys, CommandCodec.decode(noDestroysJson));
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

    @Test
    void purchasePaymentMapEncodesAsArrayOfEntries() {
        Command command = new Command.BuildWorkers(PLAYER, ORDER, 3, PAYMENT);
        ObjectNode json = CommandCodec.encode(command);
        assertTrue(json.get("payment").isArray(), "a Map must encode as an array of {key,value} entries");
        assertEquals(2, json.get("payment").size());
        assertTrue(json.get("payment").get(0).has("key") && json.get("payment").get(0).has("value"));
    }

    /**
     * {@link Command.UseStartOfBattleAbility} (M9.5) combines a {@code CardId} scalar-id field
     * ({@code ability}) with the same {@code Map<ResourceCardId, Integer>} payment shape {@code
     * BuildWorkers}/{@code PurchaseBuildingOrModule} already exercise — both decode through the
     * fully generic {@link IdCodec} reconstructor with no new code, which this pins explicitly.
     */
    @Test
    void useStartOfBattleAbilityEncodesAbilityIdAndPaymentMap() {
        Command.UseStartOfBattleAbility command =
                new Command.UseStartOfBattleAbility(PLAYER, ORDER, new CardId(20), PAYMENT);
        ObjectNode json = CommandCodec.encode(command);
        assertEquals(20, json.get("ability").intValue(), "CardId is a scalar-unwrap id");
        assertTrue(json.get("payment").isArray(), "a Map must encode as an array of {key,value} entries");
        assertEquals(2, json.get("payment").size());
        assertEquals(command, CommandCodec.decode(json));
    }

    /** {@link Command.UseConsume}'s {@code Optional<UnitId>} field round-trips both present and empty. */
    @Test
    void useConsumeOptionalUnitToDestroyRoundTrips() {
        Command.UseConsume withUnit =
                new Command.UseConsume(PLAYER, ORDER, new CardId(21), Optional.of(new UnitId(UNIT_DEF, 7)));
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
                new Command.PurchaseBuildingOrModule.Upgrade.Building(new BuildingDefId("terran_barracks")), PAYMENT);
        ObjectNode json = CommandCodec.encode(command);
        assertEquals("PurchaseBuildingOrModule", json.get(CommandCodec.TYPE_KEY).textValue());
        assertEquals("Building", json.get("upgrade").get(OutboundJson.KIND_KEY).textValue(),
                "a nested sealed union uses \"@kind\", not \"@type\"");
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
