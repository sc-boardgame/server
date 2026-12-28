package scboardgame.server.clock;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.Optional;
import scboardgame.server.codec.OutboundJson;

/**
 * The time limits of a game, both optional.
 *
 * @param gameEndsAt when the game is stopped, whoever is ahead
 */
public record ClockConfig(Optional<Instant> gameEndsAt, Optional<TurnTimer> turnTimer) {

    /** An ISO instant, e.g. {@code 2026-12-28T12:00:00Z}. */
    public static final String GAME_ENDS_AT = "SCBG_GAME_ENDS_AT";

    /** {@code {"seconds":180,"extensions":{"start":2,"max":5,"everyTurns":3}}}. */
    public static final String TURN_TIMER = "SCBG_TURN_TIMER";

    /** No limits at all. */
    public static final ClockConfig NONE = new ClockConfig(Optional.empty(), Optional.empty());

    /** @throws IllegalStateException if a variable is set but malformed */
    public static ClockConfig fromMap(Map<String, String> env) {
        return new ClockConfig(value(env, GAME_ENDS_AT).map(ClockConfig::instant), value(env, TURN_TIMER).map(ClockConfig::timer));
    }

    /** Whether there is anything to measure. */
    public boolean any() {
        return gameEndsAt.isPresent() || turnTimer.isPresent();
    }

    private static Optional<String> value(Map<String, String> env, String key) {
        return Optional.ofNullable(env.get(key)).map(String::trim).filter(s -> !s.isEmpty());
    }

    private static Instant instant(String raw) {
        try {
            return Instant.parse(raw);
        } catch (DateTimeParseException e) {
            throw new IllegalStateException(GAME_ENDS_AT + "=\"" + raw + "\" is not an ISO instant", e);
        }
    }

    private static TurnTimer timer(String raw) {
        try {
            JsonNode node = OutboundJson.mapper().readTree(raw);
            JsonNode extensions = node.path("extensions");
            return new TurnTimer(Duration.ofSeconds(integer(node, "seconds")),
                    integer(extensions, "start"), integer(extensions, "max"), integer(extensions, "everyTurns"));
        } catch (JsonProcessingException | IllegalArgumentException e) {
            throw new IllegalStateException(TURN_TIMER + ": " + e.getMessage(), e);
        }
    }

    private static int integer(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isInt()) {
            throw new IllegalArgumentException(field + " must be a whole number");
        }
        return value.intValue();
    }
}
