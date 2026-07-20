package scboardgame.server.host;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import engine.Engine;
import engine.EngineImpl;
import engine.catalog.Catalog;
import engine.catalog.CatalogFixtures;
import engine.command.Rejection;
import engine.rules.RuleId;
import engine.state.OrderId;
import engine.state.OrderType;
import engine.state.PlanetId;
import engine.state.PlayerId;
import engine.view.PlayerView;
import engine.view.RedactedEvent;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.pcollections.TreePVector;
import scboardgame.server.bootstrap.Bootstrap;
import scboardgame.server.codec.OutboundJson;

/**
 * Outbound stability against <em>real</em> shapes (phase doc Tests): drive a whole game with the
 * shared {@link GameDriver}, harvest the real {@link RedactedEvent}s it emits across many kinds
 * through a {@link Subscriber}, and assert each serializes to schema-valid, {@code kind}-tagged
 * JSON — exercising genuine event shapes, not just synthetic ones. Also serializes a real {@link
 * PlayerView} (its embedded {@code GameState} graph) and representative {@link Rejection}s (with the
 * {@code RuleId} present).
 */
class OutboundStabilityTest {

    private final Catalog catalog = CatalogFixtures.m1Stub();
    private final Engine engine = new EngineImpl(catalog);

    @Test
    void realHarvestedEventsSerializeToKindTaggedJson() {
        Bootstrap.Provisioned provisioned = Bootstrap.twoPlayerBaseGame(4242L);
        List<PlayerId> seats = provisioned.seats();
        Journal journal = new InMemoryJournal(
                new Journal.Seed(TreePVector.from(seats), provisioned.ruleset(), provisioned.seed()));

        Set<String> observedKinds = new HashSet<>();
        try (GameHost host = new GameHost(catalog, provisioned.state(), journal)) {
            Subscriber sink = new Subscriber(seats.get(0), 1 << 16);
            host.subscribe(sink);

            GameDriver.driveOneFullRound(host, engine, seats);

            List<Subscriber.Delivery> deliveries = sink.drain();
            assertTrue(deliveries.size() > 20,
                    "a full Setup + no-combat round should emit many events, got " + deliveries.size());

            for (Subscriber.Delivery delivery : deliveries) {
                RedactedEvent event = delivery.event();
                ObjectNode envelope = OutboundJson.eventEnvelope(delivery.seq(), event);
                assertEquals(OutboundJson.API_VERSION, envelope.get("apiVersion").intValue());
                assertEquals(delivery.seq(), envelope.get("seq").longValue());
                JsonNode payload = envelope.get("event");
                assertTrue(payload.isObject(), "an event serializes to a JSON object");
                assertEquals(event.getClass().getSimpleName(), payload.get("@kind").textValue(),
                        "every sealed event variant is tagged with its \"kind\"");
                // Round-trips through the shared mapper (proves it is real, valid JSON).
                assertDoesNotThrow(() -> OutboundJson.mapper().readTree(envelope.toString()));
                observedKinds.add(payload.get("@kind").textValue());
            }
        }

        // The drive genuinely touches a spread of event families, not one repeated shape.
        assertTrue(observedKinds.size() >= 10,
                "expected a variety of real event kinds, saw: " + observedKinds);
        assertTrue(observedKinds.contains("FactionChosen"), "Setup events were harvested: " + observedKinds);
    }

    @Test
    void realPlayerViewSerializes() {
        Bootstrap.Provisioned provisioned = Bootstrap.twoPlayerBaseGame(4242L);
        List<PlayerId> seats = provisioned.seats();
        Journal journal = new InMemoryJournal(
                new Journal.Seed(TreePVector.from(seats), provisioned.ruleset(), provisioned.seed()));
        try (GameHost host = new GameHost(catalog, provisioned.state(), journal)) {
            GameDriver.driveOneFullRound(host, engine, seats);
            PlayerView view = host.viewFor(seats.get(0));
            ObjectNode envelope = OutboundJson.viewEnvelope(view);
            assertEquals(OutboundJson.API_VERSION, envelope.get("apiVersion").intValue());
            assertTrue(envelope.get("view").isObject(), "a PlayerView (with its GameState graph) serializes");
            assertNotNull(envelope.get("view").get("player"));
            assertDoesNotThrow(() -> OutboundJson.mapper().readTree(envelope.toString()));
        }
    }

    @Test
    void representativeRejectionsSerializeWithRuleIdPresent() {
        PlayerId p1 = seats().get(0);
        PlanetId planet = new PlanetId("Chau Sara");
        OrderId order = new OrderId(p1, OrderType.MOBILIZE, false, 0);
        List<Rejection> rejections = List.of(
                new Rejection.NotYourTurn(p1, seats().get(1), RuleId.PLAN_BG_020),
                new Rejection.WrongPhase(RuleId.RND_BG_030),
                new Rejection.NoFriendlyPresence(planet, RuleId.PLAN_BG_040),
                new Rejection.OrderNotRevealed(order, RuleId.EXEC_BG_030),
                new Rejection.GameOver(RuleId.WIN_BG_010));

        for (Rejection rejection : rejections) {
            ObjectNode envelope = OutboundJson.rejectionEnvelope(rejection);
            JsonNode payload = envelope.get("rejection");
            assertEquals(rejection.getClass().getSimpleName(), payload.get("@kind").textValue());
            assertTrue(payload.has("rule"), "a rejection always carries its governing RuleId");
            assertEquals(OutboundJson.API_VERSION, envelope.get("apiVersion").intValue());
            assertDoesNotThrow(() -> OutboundJson.mapper().readTree(envelope.toString()));
        }
    }

    private static List<PlayerId> seats() {
        return List.of(Bootstrap.PLAYER_ONE, Bootstrap.PLAYER_TWO);
    }
}
