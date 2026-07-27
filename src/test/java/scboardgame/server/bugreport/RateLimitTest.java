package scboardgame.server.bugreport;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * {@link RateLimit}'s arithmetic, against a clock the test moves by hand — the only way to assert
 * window rollover without sleeping for ten minutes.
 */
class RateLimitTest {

    private final AtomicLong now = new AtomicLong(1_000_000L);

    @Test
    void aClientMayFileUpToItsLimitAndIsThenRefused() {
        RateLimit limit = limiter(3, 100);

        assertTrue(limit.tryAcquire("a"));
        assertTrue(limit.tryAcquire("a"));
        assertTrue(limit.tryAcquire("a"));
        assertFalse(limit.tryAcquire("a"));
    }

    @Test
    void oneClientHittingItsLimitDoesNotAffectAnother() {
        RateLimit limit = limiter(2, 100);

        assertTrue(limit.tryAcquire("a"));
        assertTrue(limit.tryAcquire("a"));
        assertFalse(limit.tryAcquire("a"));
        assertTrue(limit.tryAcquire("b"), "the limit is per caller, not a single shared bucket");
    }

    @Test
    void theWindowRollsOverAndTheAllowanceComesBack() {
        RateLimit limit = limiter(1, 100);

        assertTrue(limit.tryAcquire("a"));
        assertFalse(limit.tryAcquire("a"));

        now.addAndGet(Duration.ofMinutes(10).toMillis());

        assertTrue(limit.tryAcquire("a"), "a fixed window must actually expire");
    }

    /**
     * The global cap is what still holds when every caller shares one apparent address — behind a
     * reverse proxy or a NAT, which is the normal deployment, per-client degrades to exactly that.
     */
    @Test
    void theGlobalCapHoldsEvenWhenEveryCallerLooksDifferent() {
        RateLimit limit = limiter(100, 3);

        assertTrue(limit.tryAcquire("a"));
        assertTrue(limit.tryAcquire("b"));
        assertTrue(limit.tryAcquire("c"));
        assertFalse(limit.tryAcquire("d"), "a fresh caller must not get past an exhausted global cap");
    }

    /**
     * Hammering a limiter that has already said no must not push the window forward. A fixed window
     * that restarted on every rejected attempt would turn "wait ten minutes" into "wait ten minutes
     * after you stop trying" — which, against a client retrying in a loop, is a permanent ban that
     * nothing in the code says it intended.
     */
    @Test
    void repeatedRefusalsDoNotExtendTheWindow() {
        RateLimit limit = limiter(1, 100);

        assertTrue(limit.tryAcquire("a"));
        for (int i = 0; i < 50; i++) {
            now.addAndGet(1_000);
            assertFalse(limit.tryAcquire("a"));
        }

        now.addAndGet(Duration.ofMinutes(10).toMillis());

        assertTrue(limit.tryAcquire("a"),
                "the window is measured from the first accepted attempt, not the last refused one");
    }

    @Test
    void theRetryHintIsAWholeNumberOfSecondsAndNeverZero() {
        assertTrue(new RateLimit().retryAfterSeconds() > 0);
        assertTrue(new RateLimit(1, 1, Duration.ofMillis(5), now::get).retryAfterSeconds() >= 1,
                "a Retry-After of 0 tells a client to retry immediately, which is the opposite of the point");
    }

    private RateLimit limiter(int perClient, int global) {
        return new RateLimit(perClient, global, Duration.ofMinutes(RateLimit.WINDOW_MINUTES), now::get);
    }
}
