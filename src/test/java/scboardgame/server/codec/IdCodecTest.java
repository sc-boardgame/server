package scboardgame.server.codec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import engine.catalog.BuildingDefId;
import engine.catalog.Faction;
import engine.catalog.ModuleDefId;
import engine.catalog.Race;
import engine.catalog.Side;
import engine.catalog.UnitDefId;
import engine.state.BaseId;
import engine.state.CardId;
import engine.state.EventCardId;
import engine.state.OrderId;
import engine.state.OrderType;
import engine.state.PlanetId;
import engine.state.PlayerId;
import engine.state.ResourceCardId;
import engine.state.RouteEndpoint;
import engine.state.RouteId;
import engine.state.TransportId;
import engine.state.UnitId;
import java.lang.reflect.Type;
import org.junit.jupiter.api.Test;

/**
 * Per-id-type round-trip (phase doc Task 1, plan.md Hurdle 2): every id — scalar-unwrap and
 * composite alike, and the sealed {@code ResourceCardId} in both variants — survives {@code
 * value → JSON → value} unchanged, and the scalar/object <em>shape</em> matches the engine's own
 * {@code CatalogExporter} convention so the catalog dump and the live feed agree.
 */
class IdCodecTest {

    private static final PlayerId PLAYER = new PlayerId("player1");
    private static final PlanetId PLANET = new PlanetId("Chau Sara");
    private static final UnitDefId UNIT_DEF = new UnitDefId("terran_marine");

    private static <T> void assertRoundTrips(T value, Type type) {
        JsonNode json = IdCodec.encode(value);
        Object back = IdCodec.decode(type, json);
        assertEquals(value, back, "id must round-trip unchanged: " + value);
    }

    @Test
    void singleComponentIdsEncodeAsBareScalars() {
        assertTrue(IdCodec.encode(PLAYER).isTextual(), "PlayerId(String) unwraps to a bare string");
        assertEquals("player1", IdCodec.encode(PLAYER).textValue());
        assertTrue(IdCodec.encode(new CardId(47)).isIntegralNumber(), "CardId(int) unwraps to a bare number");
        assertEquals(47, IdCodec.encode(new CardId(47)).intValue());
        assertTrue(IdCodec.encode(UNIT_DEF).isTextual());
    }

    @Test
    void scalarUnwrapIdsRoundTrip() {
        assertRoundTrips(PLAYER, PlayerId.class);
        assertRoundTrips(PLANET, PlanetId.class);
        assertRoundTrips(new CardId(47), CardId.class);
        assertRoundTrips(new RouteId(5), RouteId.class);
        assertRoundTrips(new EventCardId(9), EventCardId.class);
        assertRoundTrips(UNIT_DEF, UnitDefId.class);
        assertRoundTrips(new BuildingDefId("terran_barracks"), BuildingDefId.class);
    }

    @Test
    void compositeIdsEncodeAsObjectsAndRoundTrip() {
        // Several of these differ from the phase-doc brief (it listed them as single-component);
        // verified composite against the engine sources, which is why encoding is generic.
        assertTrue(IdCodec.encode(new UnitId(PLAYER, UNIT_DEF, 3)).isObject(), "UnitId is composite");
        assertRoundTrips(new UnitId(PLAYER, UNIT_DEF, 3), UnitId.class);
        assertRoundTrips(new BaseId(PLAYER, 1), BaseId.class);
        assertRoundTrips(new TransportId(PLAYER, 2), TransportId.class);
        assertRoundTrips(new ModuleDefId(Race.TERRAN, engine.state.ModuleType.SUPPLY), ModuleDefId.class);
        assertRoundTrips(new RouteEndpoint(PLANET, Side.NORTH), RouteEndpoint.class);
    }

    @Test
    void orderIdRoundTripsAllFourComponents() {
        OrderId order = new OrderId(PLAYER, OrderType.MOBILIZE, true, 4);
        JsonNode json = IdCodec.encode(order);
        assertTrue(json.isObject());
        assertEquals("player1", json.get("owner").textValue());
        assertEquals("MOBILIZE", json.get("type").textValue());
        assertTrue(json.get("special").booleanValue());
        assertEquals(4, json.get("index").intValue());
        assertRoundTrips(order, OrderId.class);
    }

    @Test
    void resourceCardIdSealedVariantsRoundTripViaKind() {
        ResourceCardId area = new ResourceCardId.AreaResourceCardId(PLANET, 2);
        ResourceCardId permanent = new ResourceCardId.PermanentResourceId(PLAYER, 6);

        assertEquals("AreaResourceCardId", IdCodec.encode(area).get("@kind").textValue());
        assertEquals("PermanentResourceId", IdCodec.encode(permanent).get("@kind").textValue());

        // Decoding through the sealed interface (how a Map<ResourceCardId,…> key arrives).
        assertRoundTrips(area, ResourceCardId.class);
        assertRoundTrips(permanent, ResourceCardId.class);
        // And through the concrete variant type.
        assertRoundTrips(area, ResourceCardId.AreaResourceCardId.class);
    }

    @Test
    void enumsEncodeAsNames() {
        assertEquals("KERRIGAN", IdCodec.encode(Faction.KERRIGAN).textValue());
        assertRoundTrips(Faction.KERRIGAN, Faction.class);
        assertRoundTrips(Side.WEST, Side.class);
        assertRoundTrips(OrderType.BUILD, OrderType.class);
    }
}
