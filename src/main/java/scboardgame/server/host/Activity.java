package scboardgame.server.host;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/** Since when nothing has happened in the game, for a manager that stops the servers of idle games. */
public final class Activity {

    private final Clock clock;
    private final BooleanSupplier watched;
    private volatile Instant last;

    /** @param watched whether a person has the game open */
    public Activity(Clock clock, BooleanSupplier watched) {
        this.clock = clock;
        this.watched = watched;
        this.last = clock.instant();
    }

    /** Somebody moved, wrote or left. */
    public void noticed() {
        last = clock.instant();
    }

    /** Empty while a person has the game open. */
    public Optional<Instant> idleSince() {
        return watched.getAsBoolean() ? Optional.empty() : Optional.of(last);
    }
}
