package scboardgame.server.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import engine.state.Frame;
import engine.state.GameState;
import engine.state.PlayerId;
import org.junit.jupiter.api.Test;

class BootstrapTest {

    @Test
    void twoPlayerBaseGameBuildsAFreshContentFreeSetupState() {
        Bootstrap.Provisioned provisioned = Bootstrap.twoPlayerBaseGame(1L);

        assertEquals(2, provisioned.seats().size());
        assertEquals(new PlayerId("player1"), provisioned.seats().get(0));
        assertEquals(new PlayerId("player2"), provisioned.seats().get(1));
        assertTrue(provisioned.seats().containsAll(java.util.List.of(Bootstrap.PLAYER_ONE, Bootstrap.PLAYER_TWO)));
        assertEquals(false, provisioned.ruleset().broodWar());
        assertTrue(provisioned.ruleset().variants().isEmpty());

        GameState state = provisioned.state();
        assertEquals(1, state.flow().stack().size());
        assertInstanceOf(Frame.SetupFrame.class, state.flow().stack().get(0));
        assertTrue(state.players().isEmpty(), "nothing is minted yet");
    }

    @Test
    void differentSeedsProduceDifferentRng() {
        Bootstrap.Provisioned a = Bootstrap.twoPlayerBaseGame(1L);
        Bootstrap.Provisioned b = Bootstrap.twoPlayerBaseGame(2L);

        assertEquals(a.state().flow(), b.state().flow(), "flow shape is identical before any command");
        org.junit.jupiter.api.Assertions.assertNotEquals(a.state().rng(), b.state().rng());
    }
}
