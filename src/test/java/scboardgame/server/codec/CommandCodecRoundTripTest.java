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
        assertRoundTrips(new Command.BuildUnit(PLAYER, ORDER, UNIT_DEF, 2, PAYMENT));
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
    }

    @Test
    void purchasePaymentMapEncodesAsArrayOfEntries() {
        Command command = new Command.BuildWorkers(PLAYER, ORDER, 3, PAYMENT);
        ObjectNode json = CommandCodec.encode(command);
        assertTrue(json.get("payment").isArray(), "a Map must encode as an array of {key,value} entries");
        assertEquals(2, json.get("payment").size());
        assertTrue(json.get("payment").get(0).has("key") && json.get("payment").get(0).has("value"));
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
