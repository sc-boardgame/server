package scboardgame.server.clock;

import java.time.Duration;

/**
 * The time a seat has for a turn, and the extensions that refill it.
 *
 * @param limit      the time for one turn
 * @param start      the extensions every seat begins with
 * @param max        the most a seat can hold
 * @param everyTurns completed turns that earn one more
 */
public record TurnTimer(Duration limit, int start, int max, int everyTurns) {

    static final int SHORTEST_SECONDS = 15;
    static final int LONGEST_SECONDS = 3600;
    static final int MOST_EXTENSIONS = 10;
    static final int MOST_TURNS = 20;

    public TurnTimer {
        require("seconds", limit.toSeconds(), SHORTEST_SECONDS, LONGEST_SECONDS);
        require("extensions.max", max, 0, MOST_EXTENSIONS);
        require("extensions.start", start, 0, max);
        require("extensions.everyTurns", everyTurns, 1, MOST_TURNS);
    }

    private static void require(String what, long value, int least, int most) {
        if (value < least || value > most) {
            throw new IllegalArgumentException(what + " must be from " + least + " to " + most + ", not " + value);
        }
    }
}
