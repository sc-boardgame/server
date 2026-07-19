package scboardgame.server.stream;

import engine.state.PlayerId;
import io.javalin.http.sse.SseClient;
import io.javalin.router.JavalinDefaultRoutingApi;
import scboardgame.server.auth.Seats;
import scboardgame.server.codec.OutboundJson;
import scboardgame.server.host.GameHost;
import scboardgame.server.host.Subscriber;
import scboardgame.server.http.BearerAuth;

/**
 * {@code GET /api/events} (architecture.md §5.3, §8) — the observe channel's SSE transport. Every
 * connection resolves its seat token to a viewpoint, registers a {@link Subscriber} bound to that
 * viewpoint with {@link GameHost}'s fan-out (S1), and streams whatever that subscriber's queue
 * already holds: {@code GameHost} redacts per-viewer before the delivery ever reaches this class,
 * so this class transports {@link engine.view.RedactedEvent}s only and never re-derives "what's
 * public" itself.
 *
 * <h2>Wire shape</h2>
 *
 * Each delivery is one SSE message: {@code id: <seq>\ndata: <envelope>\n\n}, where {@code envelope}
 * is {@link OutboundJson#eventEnvelope(long, engine.view.RedactedEvent)} rendered to compact JSON
 * text (self-describing — carries its own {@code apiVersion}/{@code seq}/{@code event}, so a
 * client can process a delivery without cross-referencing the SSE {@code id:} line, which exists
 * primarily for {@code Last-Event-ID} resumption, S5). No custom SSE {@code event:} line is sent
 * (Javalin defaults it to {@code message}) — the phase doesn't call for one, and the envelope
 * already tags the payload's own kind.
 *
 * <h2>Auth timing (why a {@code before} filter, not an in-consumer check)</h2>
 *
 * Javalin's SSE handler ({@code SseHandler.handle}, verified against the 7.2.2 jar) writes status
 * {@code 200} and the {@code text/event-stream} headers and flushes them <em>before</em> it ever
 * invokes the {@code Consumer<SseClient>} passed to {@link JavalinDefaultRoutingApi#sse}. By the
 * time {@link #handle(SseClient)} runs, a 401 can no longer be expressed as an HTTP status — so the
 * seat token is resolved once in a {@code before} filter (still ahead of the handshake) purely to
 * get a real {@code 401} on a bad/missing token, and resolved again inside {@link #handle} (cheap;
 * guaranteed to succeed once the filter already passed) to obtain the {@link PlayerId} viewpoint
 * this connection's {@link Subscriber} observes as.
 *
 * <h2>Backpressure (S4's critical rule — never silently skip a seq on a still-open feed)</h2>
 *
 * The drain loop blocks on {@link Subscriber#take()} and, after every item, checks {@link
 * Subscriber#overflowed()}. {@code overflowed()} is sticky and — thanks to the queue's own
 * happens-before guarantee — guaranteed visible on the very first {@code take()} that returns a
 * delivery enqueued after the drop (see {@link Subscriber#take()}'s own note). So the loop can
 * safely forward every delivery it sees until the flag flips, then stop <em>without ever
 * forwarding the delivery that follows a gap</em>, and close the connection so the client
 * reconnects and catches up (S5) rather than silently resuming past a hole in the {@code seq} run.
 * None of this ever blocks {@code GameHost}'s single writer: {@link Subscriber#deliver} is
 * non-blocking, and this whole method runs on Javalin's own per-connection async task, not the
 * writer thread.
 */
public final class SseChannel {

    /** The observe endpoint's path (architecture.md §8). */
    public static final String PATH = "/api/events";

    /** Mirrors {@link Subscriber}'s own default queue capacity when none is given explicitly. */
    public static final int DEFAULT_SUBSCRIBER_CAPACITY = 4096;

    private final GameHost host;
    private final Seats seats;
    private final int subscriberCapacity;
    private final String path;

    public SseChannel(GameHost host, Seats seats) {
        this(host, seats, DEFAULT_SUBSCRIBER_CAPACITY);
    }

    /**
     * @param subscriberCapacity the bounded queue size handed to each connection's {@link
     *                           Subscriber}; smaller than the default only for tests that need to
     *                           force the S4 overflow/drop-connection path deterministically and
     *                           quickly rather than waiting on real socket backpressure.
     */
    public SseChannel(GameHost host, Seats seats, int subscriberCapacity) {
        this(host, seats, subscriberCapacity, PATH);
    }

    /**
     * As the 3-arg constructor, but also overriding the mount path — only so a test can register a
     * second, differently-capacitied observe endpoint against the same {@link GameHost} (to prove
     * one connection's overflow doesn't affect another's), without the production path ({@link
     * #PATH}, what {@link #SseChannel(GameHost, Seats)}/{@link #SseChannel(GameHost, Seats, int)}
     * always use) ever being anything but the fixed, documented one.
     */
    public SseChannel(GameHost host, Seats seats, int subscriberCapacity, String path) {
        this.host = host;
        this.seats = seats;
        this.subscriberCapacity = subscriberCapacity;
        this.path = path;
    }

    /** Registers the {@code before} auth filter and the SSE route itself on {@code routes}. */
    public void register(JavalinDefaultRoutingApi routes) {
        routes.before(path, ctx -> BearerAuth.requireSeat(ctx, seats));
        routes.sse(path, this::handle);
    }

    private void handle(SseClient client) {
        PlayerId seat = BearerAuth.requireSeat(client.ctx(), seats);
        Subscriber subscriber = new Subscriber(seat, subscriberCapacity);
        host.subscribe(subscriber);

        Thread worker = Thread.currentThread();
        client.onClose(() -> {
            host.unsubscribe(subscriber);
            // A client-initiated disconnect must wake a `take()` blocked forever waiting for the
            // next event that may never come.
            worker.interrupt();
        });

        try {
            while (!client.terminated()) {
                Subscriber.Delivery delivery = subscriber.take();
                if (subscriber.overflowed()) {
                    // The S4 backpressure rule: stop here, forwarding nothing enqueued after the
                    // drop, and force a reconnect rather than serve a stream with a silent gap.
                    break;
                }
                String data = OutboundJson.eventEnvelope(delivery.seq(), delivery.event()).toString();
                client.sendData(data, String.valueOf(delivery.seq()));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            host.unsubscribe(subscriber);
            client.close();
        }
    }
}
