package scboardgame.server.host;

import engine.state.PlayerId;
import engine.view.RedactedEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import scboardgame.server.chat.ChatMessage;
import scboardgame.server.clock.ClockSnapshot;

/**
 * A per-connection observe sink (architecture.md §2.1, §5.2): the viewer {@link PlayerId} whose
 * redaction viewpoint every delivered event was produced for, plus a bounded queue of {@code (seq,
 * RedactedEvent)} deliveries and the delivery cursor ({@link #lastDeliveredSeq()}). Transport-
 * agnostic on purpose — S4 plugs an SSE writer onto the same {@link #poll()}/{@link #drain()}/
 * {@link #take()} surface this class already exposes; S1 only needs an in-memory queue a test can
 * drain.
 *
 * <p>{@link #deliver(long, RedactedEvent)} is called only from {@code GameHost}'s single writer
 * thread, during fan-out, after {@code current} has already been published — never with a raw
 * {@code Event}, only the {@code RedactedEvent} already redacted for {@link #viewer()}.
 *
 * <p><b>Overflow (S4 backpressure rule):</b> a full queue means a slow/dead subscriber, and {@link
 * #deliver} must never block the single writer waiting for one to drain. Historically it simply
 * dropped the delivery — fine for an in-memory test double, but fatal for a live SSE feed: dropping
 * one event silently reopens the gap the whole {@code seq} scheme exists to prevent (a client with
 * no way to tell {@code seq} 41 was skipped rather than merely delayed). S4 turns that drop into a
 * sticky {@link #overflowed()} flag instead: the transport (S4's SSE drain loop) checks it after
 * every {@link #take()} and, once set, closes the connection rather than ever forwarding a
 * delivery that arrived after a gap — forcing the client to reconnect and catch up (S5), rather
 * than silently serving a stream with a hole in it.
 */
public final class Subscriber {

    /** What a subscriber is handed, in the order it happened. */
    public sealed interface Item permits Delivery, Said, Clocks {
    }

    /** One delivered batch element: the global {@code seq} it was assigned, and its redaction for this subscriber. */
    public record Delivery(long seq, RedactedEvent event) implements Item {
    }

    /** Something said in the chat, which has no {@code seq}: it is no part of the game. */
    public record Said(ChatMessage message) implements Item {
    }

    /** The game's clocks after a change. Only the latest ones count. */
    public record Clocks(ClockSnapshot snapshot) implements Item {
    }

    private static final int DEFAULT_CAPACITY = 4096;

    private final PlayerId viewer;
    private final BlockingQueue<Item> queue;
    private volatile long lastDeliveredSeq = -1;
    private final AtomicBoolean overflowed = new AtomicBoolean(false);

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
     * never stalls the single writer. Unlike S1's original simplification, a failed offer no longer
     * disappears silently — it sets the sticky {@link #overflowed()} flag so a live transport (S4's
     * SSE drain loop) can notice and drop the connection instead of ever serving a client a stream
     * with an undetectable hole in its {@code seq} run.
     */
    void deliver(long seq, RedactedEvent event) {
        if (queue.offer(new Delivery(seq, event))) {
            lastDeliveredSeq = seq;
        } else {
            overflowed.set(true);
        }
    }

    /** Enqueues a chat message, under the same overflow rule as {@link #deliver}. */
    void hear(ChatMessage message) {
        offer(new Said(message));
    }

    /** Enqueues the clocks, under the same overflow rule as {@link #deliver}. */
    public void show(ClockSnapshot snapshot) {
        offer(new Clocks(snapshot));
    }

    private void offer(Item item) {
        if (!queue.offer(item)) {
            overflowed.set(true);
        }
    }

    /** Removes and returns the next undelivered-to-the-caller item, or {@code null} if none is queued. */
    public Item poll() {
        return queue.poll();
    }

    /**
     * Removes and returns the next delivery, blocking until one is available. The S4 SSE drain
     * loop's steady-state call: cheaper than polling/sleeping, and — because {@link
     * BlockingQueue}'s put/take pair establishes a happens-before edge — any {@link #deliver} that
     * ran (successfully or not) strictly before the item this call returns was enqueued is fully
     * visible once this call returns, including a same-batch {@link #overflowed()} flip. That's what
     * lets a caller check {@link #overflowed()} right after each {@link #take()} and be sure it
     * never forwards a delivery that arrived after the gap.
     */
    public Item take() throws InterruptedException {
        return queue.take();
    }

    /**
     * As {@link #take()}, but gives up after {@code timeout} and returns {@code null} instead of
     * blocking forever. The same happens-before guarantee applies to a delivery it does return.
     *
     * <p>Exists for a transport that has something to do while nothing is arriving — the SSE
     * channel's keepalive comment ({@code SseChannel.drainLive}). A plain {@link #take()} parks the
     * connection's thread until the next event, which on a turn-based game can be minutes: long
     * enough for an intermediary to reap the socket, and long enough that the server never notices a
     * client that has silently gone away.
     */
    public Item poll(long timeout, TimeUnit unit) throws InterruptedException {
        return queue.poll(timeout, unit);
    }

    /** Drains every currently-queued game delivery, in order, without blocking; anything else is dropped. */
    public List<Delivery> drain() {
        List<Item> drained = new ArrayList<>();
        queue.drainTo(drained);
        return drained.stream().filter(Delivery.class::isInstance).map(Delivery.class::cast).toList();
    }

    /**
     * Whether a delivery to this subscriber has ever been dropped because the queue was full (S4
     * backpressure rule). Sticky — once tripped, it never clears, because a transport must close
     * the connection on the very first overflow rather than risk resuming past a gap.
     */
    public boolean overflowed() {
        return overflowed.get();
    }
}
