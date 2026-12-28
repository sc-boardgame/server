package scboardgame.server.clock;

import engine.state.PlayerId;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/** All clocks at one moment, the same for every seat. Times are what is left, so a client's own clock doesn't matter. */
public record ClockSnapshot(
        Optional<Duration> gameLeft, boolean timeUp, Optional<TurnTimer> timer, boolean started,
        List<Seat> seats, Optional<Vote> vote, List<ForfeitOffer> forfeitOffers) {

    /** Who makes a seat's moves. */
    public enum By {
        HUMAN,
        AI,
        /** The players voted for an AI, which hasn't taken the seat yet. */
        AI_COMING,
        /** The players voted the seat out. */
        REMOVED,
        /** The player gave up. */
        FORFEITED
    }

    /**
     * @param left    the time left if the seat's clock runs now
     * @param random  whether the server is making random moves for the seat
     * @param strikes turns in a row that ended with random moves and without a sign of the player
     */
    public record Seat(PlayerId player, By by, Optional<Duration> left, Duration limit, int extensions,
                       boolean random, int strikes) {
    }

    /** The vote about a seat whose player is gone. Who voted is public, what they chose isn't. */
    public record Vote(PlayerId about, Duration left, List<PlayerId> voters, List<PlayerId> voted) {
    }

    /** An AI that wants to give up, and whom it asks. Who answered is public, what they said isn't. */
    public record ForfeitOffer(PlayerId ai, List<PlayerId> voters, List<PlayerId> voted) {
    }
}
