package scboardgame.server.bugreport;

import java.time.Duration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * A fixed-window counter, per caller and overall, guarding {@code POST /api/bug-report}.
 *
 * <h2>Why this endpoint needs one at all</h2>
 *
 * It is the only endpoint on this server that causes a write to a <em>third party's</em> system,
 * and — matching every other {@code /api} endpoint that carries no viewpoint — it requires no
 * token. Those two together are the whole argument: without a limit, one stuck client retry loop or
 * one hostile page fills somebody's issue tracker, and the account's GitHub rate limit gets spent by
 * whoever asks fastest.
 *
 * <h2>The numbers</h2>
 *
 * {@value #PER_CLIENT_LIMIT} per client and {@value #GLOBAL_LIMIT} overall per
 * {@value #WINDOW_MINUTES}-minute window. A human filing bug reports files one, maybe three if the
 * first two were about the same thing; a client looping on a failed submit produces hundreds. The
 * limits sit far above the first and far below the second, which is the only property that matters
 * — being exactly right is neither achievable nor necessary.
 *
 * <p>The <b>global</b> limit is the one doing the real work. Per-client is keyed on the peer
 * address, which behind a reverse proxy or a NAT collapses to a single key for every user, so it
 * degrades to "the whole deployment shares one bucket" rather than to "no limit at all". The global
 * cap makes that degradation harmless instead of load-bearing.
 *
 * <h2>Attempts count, not successes</h2>
 *
 * A rejected report costs the same parse and the same connection as an accepted one, so the check
 * happens before the body is parsed and consumes quota either way. Charging only for successes
 * would leave a flood of malformed requests completely unbounded.
 */
public final class RateLimit {

    /** Reports one caller may file per window. */
    public static final int PER_CLIENT_LIMIT = 5;

    /** Reports the whole server may file per window, whoever asks. */
    public static final int GLOBAL_LIMIT = 30;

    /** The window length, in minutes. */
    public static final int WINDOW_MINUTES = 10;

    /**
     * When the per-client map is allowed to grow before expired entries are swept. Bounds memory
     * against a caller that varies its source address: the map cannot exceed this by more than one
     * window's worth of genuinely-active callers.
     */
    private static final int SWEEP_THRESHOLD = 4_096;

    private final int perClientLimit;
    private final int globalLimit;
    private final long windowMillis;
    private final LongSupplier clock;
    private final Map<String, Window> perClient = new HashMap<>();
    private final Window global = new Window();

    /**
     * A window starts at {@code 0} rather than at a "never" sentinel: {@code now - Long.MIN_VALUE}
     * overflows to a negative number, which would make a fresh window look brand-new forever and
     * so never expire. Zero needs no special case — any real clock reading is already past one
     * window's worth of milliseconds from the epoch, so the first {@link #exhausted} call anchors
     * the window at {@code now} exactly as an explicit "uninitialized" branch would.
     */
    private static final class Window {
        long startedAt;
        int count;
    }

    /** The production limiter: the constants above, against the system clock. */
    public RateLimit() {
        this(PER_CLIENT_LIMIT, GLOBAL_LIMIT, Duration.ofMinutes(WINDOW_MINUTES), System::currentTimeMillis);
    }

    /** As {@link #RateLimit()}, with explicit limits and clock — the seam its tests drive. */
    public RateLimit(int perClientLimit, int globalLimit, Duration window, LongSupplier clock) {
        this.perClientLimit = perClientLimit;
        this.globalLimit = globalLimit;
        this.windowMillis = window.toMillis();
        this.clock = clock;
    }

    /** How long a rejected caller is told to wait. The window length, rounded to whole seconds. */
    public long retryAfterSeconds() {
        return Math.max(1, windowMillis / 1000);
    }

    /**
     * Charges one attempt against {@code client} and the global bucket.
     *
     * <p>Synchronized rather than lock-free: this is one hash lookup on a request path that is
     * about to make a network call to GitHub, so contention here is not measurable, and a correct
     * counter is worth more than a clever one.
     *
     * @return {@code true} if the attempt may proceed. When {@code false}, nothing was consumed
     *         beyond what was already counted — a rejected caller cannot push the global bucket
     *         further by retrying.
     */
    public synchronized boolean tryAcquire(String client) {
        long now = clock.getAsLong();
        sweepIfCrowded(now);

        Window clientWindow = perClient.computeIfAbsent(client, unused -> new Window());
        if (exhausted(clientWindow, now, perClientLimit) || exhausted(global, now, globalLimit)) {
            return false;
        }
        clientWindow.count++;
        global.count++;
        return true;
    }

    /**
     * Rolls {@code window} over if it has expired, then reports whether it is already at {@code
     * limit}. Deliberately does not increment: both buckets are checked before either is charged,
     * so a request refused by the global limit does not silently spend the client's allowance.
     */
    private boolean exhausted(Window window, long now, int limit) {
        if (now - window.startedAt >= windowMillis) {
            window.startedAt = now;
            window.count = 0;
        }
        return window.count >= limit;
    }

    private void sweepIfCrowded(long now) {
        if (perClient.size() < SWEEP_THRESHOLD) {
            return;
        }
        Iterator<Map.Entry<String, Window>> entries = perClient.entrySet().iterator();
        while (entries.hasNext()) {
            if (now - entries.next().getValue().startedAt >= windowMillis) {
                entries.remove();
            }
        }
    }
}
