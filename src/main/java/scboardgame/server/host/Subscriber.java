package scboardgame.server.host;

import engine.state.PlayerId;
import engine.view.RedactedEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * A per-connection observe sink (architecture.md §2.1, §5.2): the viewer {@link PlayerId} whose
 * redaction viewpoint every delivered event was produced for, plus a bounded queue of {@code (seq,
 * RedactedEvent)} deliveries and the delivery cursor ({@link #lastDeliveredSeq()}). Transport-
 * agnostic on purpose — S4 plugs an SSE writer onto the same {@link #poll()}/{@link #drain()}
 * surface this class already exposes; S1 only needs an in-memory queue a test can drain.
 *
 * <p>{@link #deliver(long, RedactedEvent)} is called only from {@code GameHost}'s single writer
 * thread, during fan-out, after {@code current} has already been published — never with a raw
 * {@code Event}, only the {@code RedactedEvent} already redacted for {@link #viewer()}.
 */
public final class Subscriber {

    /** One delivered batch element: the global {@code seq} it was assigned, and its redaction for this subscriber. */
    public record Delivery(long seq, RedactedEvent event) {
    }

    private static final int DEFAULT_CAPACITY = 4096;

    private final PlayerId viewer;
    private final BlockingQueue<Delivery> queue;
    private volatile long lastDeliveredSeq = -1;

    public Subscriber(PlayerId viewer) {
        this(viewer, DEFAULT_CAPACITY);
    }

    public Subscriber(PlayerId viewer, int capacity) {
        this.viewer = viewer;
        this.queue = new LinkedBlockingQueue<>(capacity);
    }

    /** The seat this subscriber observes the game as — every delivery was redacted for exactly this viewpoint. */
    public PlayerId viewer() {
        return viewer;
    }

    /** The {@code seq} of the most recent delivery this subscriber has been handed (-1 if none yet). */
    public long lastDeliveredSeq() {
        return lastDeliveredSeq;
    }

    /**
     * Enqueues one delivery. Called only by {@code GameHost}'s fan-out step, already carrying this
     * subscriber's own redaction of the event. Non-blocking: a full queue (a slow/dead subscriber)
     * drops the delivery rather than stalling the single writer — an S1 simplification a durable
     * catch-up window (S6) or backpressure policy can replace later without touching {@code
     * GameHost}'s own pipeline.
     */
    void deliver(long seq, RedactedEvent event) {
        queue.offer(new Delivery(seq, event));
        lastDeliveredSeq = seq;
    }

    /** Removes and returns the next undelivered-to-the-caller item, or {@code null} if none is queued. */
    public Delivery poll() {
        return queue.poll();
    }

    /** Drains every currently-queued delivery, in order, without blocking. */
    public List<Delivery> drain() {
        List<Delivery> drained = new ArrayList<>();
        queue.drainTo(drained);
        return drained;
    }
}
