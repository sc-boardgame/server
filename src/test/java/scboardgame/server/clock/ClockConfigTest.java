package scboardgame.server.clock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import scboardgame.server.bootstrap.GameConfig;

class ClockConfigTest {

    @Test
    void readsBothLimits() {
        ClockConfig config = ClockConfig.fromMap(Map.of(
                ClockConfig.GAME_ENDS_AT, "2026-12-28T12:00:00Z",
                ClockConfig.TURN_TIMER, "{\"seconds\":180,\"extensions\":{\"start\":2,\"max\":5,\"everyTurns\":3}}"));
        assertEquals(Optional.of(Instant.parse("2026-12-28T12:00:00Z")), config.gameEndsAt());
        assertEquals(Optional.of(new TurnTimer(Duration.ofMinutes(3), 2, 5, 3)), config.turnTimer());
    }

    @Test
    void withoutThemThereAreNoLimits() {
        assertEquals(ClockConfig.NONE, ClockConfig.fromMap(Map.of(ClockConfig.TURN_TIMER, " ")));
        assertEquals(ClockConfig.NONE, GameConfig.fromMap(Map.of(
                GameConfig.REPLAY_ONLY, "true", ClockConfig.GAME_ENDS_AT, "2026-12-28T12:00:00Z")).clocks());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{", "{}", "{\"seconds\":180}", "{\"seconds\":\"180\",\"extensions\":{\"start\":2,\"max\":5,\"everyTurns\":3}}",
        "{\"seconds\":5,\"extensions\":{\"start\":2,\"max\":5,\"everyTurns\":3}}",
        "{\"seconds\":180,\"extensions\":{\"start\":6,\"max\":5,\"everyTurns\":3}}",
        "{\"seconds\":180,\"extensions\":{\"start\":2,\"max\":5,\"everyTurns\":0}}"
    })
    void aMalformedTurnTimerStopsTheServer(String raw) {
        Exception refused = assertThrows(IllegalStateException.class,
                () -> ClockConfig.fromMap(Map.of(ClockConfig.TURN_TIMER, raw)));
        assertTrue(refused.getMessage().contains(ClockConfig.TURN_TIMER), refused.getMessage());
    }

    @Test
    void aMalformedEndStopsTheServer() {
        assertThrows(IllegalStateException.class, () -> ClockConfig.fromMap(Map.of(ClockConfig.GAME_ENDS_AT, "tomorrow")));
    }
}
