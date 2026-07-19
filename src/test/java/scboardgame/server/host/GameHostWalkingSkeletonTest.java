package scboardgame.server.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import engine.Engine;
import engine.EngineImpl;
import engine.catalog.Catalog;
import engine.catalog.CatalogFixtures;
import engine.state.Frame;
import engine.state.GameState;
import engine.state.PlayerId;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.pcollections.TreePVector;
import scboardgame.server.bootstrap.Bootstrap;

/**
 * S1's central correctness proof (the phase doc's "walking-skeleton drive test"): from {@code
 * Bootstrap.twoPlayerBaseGame}'s {@code newGame} state, repeatedly submit a command drawn from
 * {@code Engine.legalCommands} through {@code GameHost.submit}, driving through Setup and one full
 * no-combat round back to a fresh {@code PlanningFrame} — entirely through the pipeline under
 * test, never by touching the engine directly.
 */
class GameHostWalkingSkeletonTest {

    private final Catalog catalog = CatalogFixtures.m1Stub();
    private final Engine verificationEngine = new EngineImpl(catalog);

    @Test
    void drivesFromNewGameThroughSetupAndOneFullRoundBackToAFreshPlanningFrame() throws IOException, ClassNotFoundException {
        Bootstrap.Provisioned provisioned = Bootstrap.twoPlayerBaseGame(4242L);
        List<PlayerId> seats = provisioned.seats();
        Journal journal = new InMemoryJournal(
                new Journal.Seed(TreePVector.from(seats), provisioned.ruleset(), provisioned.seed()));
        GameHost host = new GameHost(catalog, provisioned.state(), journal);
        try {
            assertEquals(GameStatus.Phase.SETUP, host.status().phase());

            int submitted = GameDriver.driveOneFullRound(host, verificationEngine, seats);

            assertTrue(submitted > 0, "the drive should have submitted at least one command");

            GameState finalState = host.currentState();
            // A fresh Planning frame means no sub-frame (Build/Mobilize/Battle) is still open
            // above it either: the stack is back down to exactly the one phase frame.
            assertEquals(1, finalState.flow().stack().size(),
                    "no dangling sub-frame should remain open: " + finalState.flow().stack());
            Frame root = finalState.flow().stack().get(0);
            assertInstanceOf(Frame.PlanningFrame.class, root,
                    "the drive must end back on a fresh Planning frame: " + finalState.flow().stack());
            assertEquals(GameStatus.Phase.PLANNING, host.status().phase());

            // Every command actually accepted along the way was journaled, contiguously, from seq 1.
            assertTrue(journal.size() > 0);
            long expectedNextSeq = 1;
            for (Journal.Entry entry : journal.entriesFrom(0)) {
                assertEquals(expectedNextSeq, entry.firstSeq(), "journal entries must be contiguous with no gaps");
                expectedNextSeq += entry.events().size();
            }

            // Two seats both have a coherent, redacted view/status at the end (never a raw Event/GameState).
            for (PlayerId seat : seats) {
                assertInstanceOf(engine.view.PlayerView.class, host.viewFor(seat));
            }

            // Serialization round-trip of the mid/end-game `current` (GameState is Serializable) —
            // a standing convention (plan.md §4), cheap here, catches drift early.
            GameState restored = roundTrip(finalState);
            assertEquals(finalState, restored);
        } finally {
            host.close();
        }
    }

    private static GameState roundTrip(GameState state) throws IOException, ClassNotFoundException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(state);
        }
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            return (GameState) in.readObject();
        }
    }
}
