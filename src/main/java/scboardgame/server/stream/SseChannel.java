package scboardgame.server.stream;

import engine.event.Event;
import engine.state.PlayerId;
import engine.view.EventRedactor;
import engine.view.RedactedEvent;
import io.javalin.http.HandlerType;
import io.javalin.http.sse.SseClient;
import io.javalin.router.JavalinDefaultRoutingApi;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import scboardgame.server.auth.Seats;
import scboardgame.server.chat.ChatHandler;
import scboardgame.server.clock.ClockHandler;
import scboardgame.server.codec.OutboundJson;
import scboardgame.server.host.GameHost;
import scboardgame.server.host.Journal;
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
 *
 * <h2>S5 — resumption via {@code Last-Event-ID}</h2>
 *
 * A reconnecting client sends the last {@code id:} it saw as the {@code Last-Event-ID} request
 * header (SSE clients do this automatically; a test can set it manually). Three cases:
 *
 * <ul>
 *   <li><b>absent</b> — no history to resume; behaves exactly as before (live from now, no
 *       replay, no filtering);
 *   <li><b>present, within the retention window</b> — <b>subscribe-then-backfill</b> (Hazard B):
 *       the {@link Subscriber} is registered <em>before</em> anything else happens, so every event
 *       committed from that instant on is guaranteed to reach it; the watermark is then read
 *       ({@link GameHost#watermark()}), the journal is replayed for {@code (lastSeen, watermark]}
 *       re-redacted for this viewer ({@link #backfill}), and only then is the live queue drained,
 *       skipping anything with {@code seq <= watermark} since it was just replayed. This ordering
 *       — subscribe, *then* read the watermark, *then* replay, *then* drain live with a skip floor
 *       — is what makes the boundary gap-free *and* duplicate-free: see this class's own {@link
 *       #handle} for the full argument;
 *   <li><b>present, past the window</b> — the client is too far behind for the configured
 *       retention window to bridge. Rather than silently gap, the server sends a distinct SSE
 *       {@value #BOOTSTRAP_REQUIRED_EVENT} control event (never a normal {@code message} delivery,
 *       so it can't be mistaken for a redacted game event) carrying the current watermark, then
 *       closes. The client re-bootstraps via {@code GET /api/view} and reconnects with that fresh
 *       snapshot's own {@code seq} as its next {@code Last-Event-ID} — always safe, since the
 *       journal is the durable, re-foldable truth (architecture.md §5.4): the window is a tuning
 *       knob, never a correctness boundary.
 * </ul>
 *
 * <h2>Keepalive — why an idle stream still writes</h2>
 *
 * A turn-based game's feed is idle most of the time: minutes can pass between one player's command
 * and the next. An idle TCP connection that carries no bytes is not, however, a connection anyone
 * else agrees is alive. A mobile carrier's NAT or an intermediate proxy reaps it; a phone that
 * sleeps has its sockets torn down by the OS. In every one of those cases the peer is never told —
 * both ends go on holding a socket that will never carry another byte.
 *
 * <p>That is invisible to both sides here, and the cost is asymmetric but real on each:
 *
 * <ul>
 *   <li><b>The client</b> is frozen while believing itself live. It has no request outstanding to
 *       fail and no error to react to; the stream simply never delivers again. (The
 *       {@code ui-console} client now watchdogs its own reads for exactly this reason, but a
 *       timeout can only ever be a fallback — it cannot distinguish "quiet" from "dead" without
 *       traffic to measure.)
 *   <li><b>The server</b> leaks the connection: {@link #drainLive} parks a thread on the
 *       subscriber's queue and the {@link Subscriber} stays registered with {@link GameHost}'s
 *       fan-out, for a client that is never coming back — until the next event happens to be
 *       delivered and the write finally fails.
 * </ul>
 *
 * <p>So the drain loop waits with a timeout rather than indefinitely, and writes an SSE comment
 * line every {@link #DEFAULT_KEEPALIVE_MILLIS} that passes with nothing to send. A comment is
 * invisible to any spec-compliant client — no {@code id:}, no {@code data:}, so it can neither be
 * mistaken for a delivery nor disturb {@code Last-Event-ID} resumption — but it is bytes, which is
 * all any of the three parties above needed. It keeps intermediaries from reaping the connection,
 * it gives a client watchdog real traffic to measure, and, because Javalin's emitter marks the
 * client closed when a write fails rather than throwing, it is also how <em>this</em> side learns a
 * connection has died: the next loop check sees {@link SseClient#terminated()} and lets both the
 * thread and the subscriber go.
 */
public final class SseChannel {

    /** The observe endpoint's path (architecture.md §8). */
    public static final String PATH = "/api/events";

    /** Mirrors {@link Subscriber}'s own default queue capacity when none is given explicitly. */
    public static final int DEFAULT_SUBSCRIBER_CAPACITY = 4096;

    /**
     * The default retention window (S5), in events: how many events a {@code Last-Event-ID}
     * reconnect is willing to replay from the journal before giving up and signaling re-bootstrap.
     * Generous by default — the journal never actually trims (S6 durability lands behind the same
     * {@code Journal} interface without changing this), so this is purely a policy knob, not a
     * reflection of what's actually retained; a test shrinks it to force the past-window path
     * deterministically without needing to actually commit an enormous number of events.
     */
    public static final int DEFAULT_RETENTION_WINDOW = 10_000;

    /**
     * The SSE {@code event:} name for the S5 re-bootstrap control signal (see this class's own
     * top-level note). Distinct from the default {@code message} event every normal delivery uses,
     * so a client can dispatch on it without inspecting the payload shape first.
     */
    public static final String BOOTSTRAP_REQUIRED_EVENT = "bootstrap-required";

    /** The SSE {@code event:} name of a chat message. */
    public static final String CHAT_EVENT = "chat";

    /** The SSE {@code event:} name of the game's clocks. */
    public static final String CLOCKS_EVENT = "clocks";

    /**
     * How long the drain loop waits for a delivery before writing a keepalive comment instead (see
     * this class's own keepalive note). Comfortably under the shortest idle timeout anything in the
     * path is likely to apply — carrier NATs commonly reap at 30s, and {@code ui-console}'s client
     * watchdog is 60s — so several keepalives are missed before any of them concludes the
     * connection is dead. Four writes a minute per connection, each a handful of bytes.
     */
    public static final long DEFAULT_KEEPALIVE_MILLIS = 15_000L;

    /**
     * How long after the last message a comment follows it. Safari on iPhones can hold back the end of
     * an HTTP/2 stream until more data comes, so without this a message is seen up to a keepalive late.
     */
    static final long FOLLOW_UP_MILLIS = 250L;

    /**
     * Streams one seat may have open. A player has a tab or two, and a phone that lost its connection
     * leaves one behind until the next keepalive; past this the oldest is closed.
     */
    public static final int MAX_STREAMS_PER_SEAT = 12;

    private static final String LAST_EVENT_ID_HEADER = "Last-Event-ID";

    /**
     * The priming comment's text (arbitrary — a comment line carries no semantic payload, only its
     * presence and its flush matter). See {@link #handle(SseClient)}'s priming write for why this
     * exists.
     */
    private static final String PRIMING_COMMENT = "ok";

    /**
     * The keepalive comment's text. Distinct from {@link #PRIMING_COMMENT} only so the two are
     * telling apart in a packet capture; a comment line carries no semantics either way.
     */
    private static final String KEEPALIVE_COMMENT = "keepalive";

    private final GameHost host;
    private final Seats seats;
    private final int subscriberCapacity;
    private final String path;
    private final int retentionWindow;
    private final long keepAliveMillis;
    private Consumer<Subscriber> greeting = _ -> {
    };
    private Runnable farewell = () -> {
    };
    /** Each seat's open streams, the oldest first. Guarded by itself. */
    private final Map<PlayerId, Deque<SseClient>> open = new HashMap<>();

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
        this(host, seats, subscriberCapacity, path, DEFAULT_RETENTION_WINDOW);
    }

    /**
     * As the 4-arg constructor, but also overriding the S5 retention window — only so a test can
     * shrink it to force the past-window/re-bootstrap path deterministically, without the
     * production default ({@link #DEFAULT_RETENTION_WINDOW}, what every other constructor uses)
     * ever being anything but the generous, documented one.
     */
    public SseChannel(GameHost host, Seats seats, int subscriberCapacity, String path, int retentionWindow) {
        this(host, seats, subscriberCapacity, path, retentionWindow, DEFAULT_KEEPALIVE_MILLIS);
    }

    /**
     * As the 5-arg constructor, but also overriding the keepalive period — only so a test can
     * shrink it from {@link #DEFAULT_KEEPALIVE_MILLIS} to something it can observe within a test's
     * patience, without the production default ever being anything but the documented one.
     */
    public SseChannel(
            GameHost host,
            Seats seats,
            int subscriberCapacity,
            String path,
            int retentionWindow,
            long keepAliveMillis) {
        this.host = host;
        this.seats = seats;
        this.subscriberCapacity = subscriberCapacity;
        this.path = path;
        this.retentionWindow = retentionWindow;
        this.keepAliveMillis = keepAliveMillis;
    }

    /** Has {@code greeting} called with every new connection, before anything else is sent on it. */
    public SseChannel greeting(Consumer<Subscriber> greeting) {
        this.greeting = greeting;
        return this;
    }

    /** Has {@code farewell} called whenever a connection ends. */
    public SseChannel farewell(Runnable farewell) {
        this.farewell = farewell;
        return this;
    }

    /** Whether a seat that no AI plays has a stream open. */
    public boolean watched() {
        synchronized (open) {
            return open.entrySet().stream().anyMatch(seat -> !seat.getValue().isEmpty() && !seats.isAi(seat.getKey()));
        }
    }

    /**
     * Registers the {@code before} auth filter and the SSE route itself on {@code routes}.
     *
     * <p><b>The filter deliberately does not run for {@code OPTIONS}.</b> A CORS preflight carries
     * no {@code Authorization} header — by specification, the browser strips credentials from it —
     * so authenticating it would reject every preflight with 401 and the real request would never
     * be sent. Because this is a {@code before} filter and Javalin registers plugin handlers after
     * the routes declared in {@code Javalin.create}, it runs <em>ahead</em> of the CORS plugin's
     * own handler, so without this guard it wins and the stream can never start cross-origin.
     *
     * <p>That failure is invisible from the server side: the log shows a 401 on an {@code OPTIONS}
     * nobody sent deliberately, and the browser reports only that the {@code EventSource} did not
     * connect. This is precisely the "it fails in a way that looks like the stream just never
     * starts" case {@code manager/docs/implementation/contracts.md} §2.3 warns about — found by
     * {@code http.CorsTest.theEventStreamIsInsideTheCorsScope}, not by inspection.
     *
     * <p>Skipping the filter exposes nothing: an {@code OPTIONS} never reaches {@link #handle}, and
     * a preflight response carries no game data. When CORS is not configured at all the request
     * simply 404s, exactly as it did before.
     */
    public void register(JavalinDefaultRoutingApi routes) {
        routes.before(path, ctx -> {
            if (ctx.method() == HandlerType.OPTIONS) {
                return;
            }
            BearerAuth.requireSeat(ctx, seats);
        });
        routes.sse(path, this::handle);
    }

    /**
     * The connection lifecycle. {@link GameHost#subscribe} is always the very first thing this
     * method does — the subscribe-then-backfill ordering Hazard B depends on. Everything after
     * (parsing {@code Last-Event-ID}, reading the watermark, replaying the journal) only decides
     * <em>what gets sent first</em>; the subscriber is already accumulating live deliveries in the
     * background the whole time, exactly as S4 did with no history to resume.
     */
    private void handle(SseClient client) {
        PlayerId seat = BearerAuth.requireSeat(client.ctx(), seats);
        Subscriber subscriber = new Subscriber(seat, subscriberCapacity);
        host.subscribe(subscriber);
        greeting.accept(subscriber);

        Thread worker = Thread.currentThread();
        client.onClose(() -> {
            host.unsubscribe(subscriber);
            // Closed from outside (see `disconnect`): wake the wait for the next event.
            if (Thread.currentThread() != worker) {
                worker.interrupt();
            }
        });
        opened(seat, client);

        // Firefox priming byte: Javalin flushes the SSE response status/headers before this
        // method ever runs (see this class's own "Auth timing" note above), but on an otherwise
        // idle connection — no backfill, no live event yet — not a single body byte follows until
        // something is actually delivered. Chromium's fetch() resolves on headers alone; Firefox's
        // does not resolve until at least one body byte arrives, so an idle stream hangs the
        // client's fetch-based reader indefinitely. An SSE comment line (`: ok\n`) is invisible to
        // any spec-compliant client (no `id:`/`data:`, so it can't affect Last-Event-ID
        // resumption or be mistaken for a delivery) and `sendComment` flushes it immediately
        // (verified against the 7.2.2 jar: `SseClient.sendComment` → `Emitter.emit(String)`,
        // which writes `: <line>\n` per line and then calls `HttpServletResponse.flushBuffer()`
        // before returning). Emitting it here, once, ahead of the three-way branch below, covers
        // all three paths (no-Last-Event-ID drain, backfill+drain, and bootstrap-required) with a
        // single write.
        try {
            client.sendComment(PRIMING_COMMENT);
            // The seat may have been given a new token between the check above and `opened`.
            BearerAuth.requireSeat(client.ctx(), seats);
            Long lastSeen = parseLastEventId(client.ctx().header(LAST_EVENT_ID_HEADER));
            if (lastSeen == null) {
                // S4 behavior, unchanged: no history to resume, so no watermark comparison is
                // needed at all — just drain whatever the subscriber accumulates from now on.
                drainLive(client, subscriber, Long.MIN_VALUE);
                return;
            }

            // Read strictly after `subscribe` (Hazard B): every event with seq > watermark is now
            // guaranteed to still reach `subscriber`'s queue, because no fan-out for such an event
            // could possibly have started before this subscriber was registered — its seq wasn't
            // even assigned yet at that point (seqs are assigned strictly increasing, on the one
            // writer thread, before `current` is ever published).
            long watermark = host.watermark();
            long missed = watermark - lastSeen;
            if (missed > retentionWindow) {
                client.sendEvent(BOOTSTRAP_REQUIRED_EVENT, OutboundJson.bootstrapRequiredEnvelope(watermark).toString());
                return;
            }

            backfill(client, seat, lastSeen, watermark);
            // Skip anything <= watermark: it was just replayed above, and — thanks to the race
            // window right at this exact boundary — may *also* still be sitting in the live
            // queue (subscribed before the commit's fan-out ran, but the commit itself landed
            // before we captured `watermark`). Skipping avoids delivering it twice; nothing with
            // seq > watermark is ever skipped, so nothing is ever dropped either.
            drainLive(client, subscriber, watermark);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            host.unsubscribe(subscriber);
            closed(seat, client);
            client.close();
            // Javalin runs what is left of the request after this method. Once the connection is gone,
            // Jetty may already have recycled the response, and Javalin 7.3.0 then handles the resulting
            // exception with a handler that throws it again, without end and with a stack trace each time.
            client.ctx().skipRemainingHandlers();
        }
    }

    /** Closes every stream of this seat, for when its token was replaced. */
    public void disconnect(PlayerId seat) {
        List<SseClient> streams;
        synchronized (open) {
            streams = List.copyOf(open.getOrDefault(seat, new ArrayDeque<>()));
        }
        streams.forEach(SseClient::close);
    }

    private void opened(PlayerId seat, SseClient client) {
        SseClient oldest = null;
        synchronized (open) {
            Deque<SseClient> streams = open.computeIfAbsent(seat, unused -> new ArrayDeque<>());
            streams.addLast(client);
            if (streams.size() > MAX_STREAMS_PER_SEAT) {
                oldest = streams.removeFirst();
            }
        }
        if (oldest != null) {
            oldest.close();
        }
    }

    private void closed(PlayerId seat, SseClient client) {
        synchronized (open) {
            open.getOrDefault(seat, new ArrayDeque<>()).remove(client);
        }
        farewell.run();
    }

    /**
     * Replays every journal event with {@code seq} in {@code (lastSeen, watermark]}, re-redacted
     * for {@code seat} from the raw {@link Event} (never a cached per-viewer copy — the journal is
     * the one durable truth this re-derives from every time, architecture.md §5.4/§7).
     *
     * <p>Deliberately scans the journal from its very start ({@link Journal#entriesFrom(long) 0})
     * rather than {@code entriesFrom(lastSeen + 1)}: {@link Journal#entriesFrom} filters whole
     * <em>entries</em> by {@code firstSeq}, but one multi-event batch can straddle a client's
     * {@code lastSeen} — the SSE drain loop forwards one event per message, so a connection can
     * legitimately drop after delivering only the first few events of a batch. Filtering entries
     * by {@code firstSeq >= lastSeen + 1} would silently skip such a straddling batch's later
     * events (a real gap), so this filters per-<em>event</em> {@code seq} instead, over every
     * entry. The in-memory journal never trims, so this is a bounded, cheap scan for a first
     * draft; a seq-indexed lookup would be the natural optimization if S6's durable journal ever
     * makes this scan expensive.
     */
    private void backfill(SseClient client, PlayerId seat, long lastSeen, long watermark) {
        for (Journal.Entry entry : host.journal().entriesFrom(0)) {
            List<Event> events = entry.events();
            for (int i = 0; i < events.size(); i++) {
                long seq = entry.firstSeq() + i;
                if (seq <= lastSeen) {
                    continue;
                }
                if (seq > watermark) {
                    // Entries commit in strictly increasing seq order, so nothing later in the
                    // journal can matter for this reconnect's backfill either.
                    return;
                }
                RedactedEvent redacted = EventRedactor.redact(events.get(i), seat);
                String data = OutboundJson.eventEnvelope(seq, redacted).toString();
                client.sendData(data, String.valueOf(seq));
            }
        }
    }

    /**
     * The steady-state drain loop (S4), now with an optional {@code skipUpTo} floor: any delivery
     * with {@code seq <= skipUpTo} is silently dropped from the *live* forward (S5's boundary
     * de-dup) rather than ever reaching the socket twice. {@code Long.MIN_VALUE} disables the
     * floor entirely — the plain S4 behavior for a fresh connection with nothing to resume.
     *
     * <p>Waits with a timeout rather than indefinitely, writing a keepalive comment for each
     * timeout — see this class's keepalive note for the three separate problems an idle,
     * byte-free connection causes. The {@link Subscriber#overflowed()} check stays exactly where
     * it was, immediately after a delivery is taken, which is the position S4's backpressure
     * argument depends on; a timeout is not a delivery and cannot reorder it.
     */
    private void drainLive(SseClient client, Subscriber subscriber, long skipUpTo) throws InterruptedException {
        // What was sent before, a backfill for example, needs its follow-up too.
        boolean followUp = true;
        while (!client.terminated()) {
            long patience = followUp ? Math.min(FOLLOW_UP_MILLIS, keepAliveMillis) : keepAliveMillis;
            Subscriber.Item item = subscriber.poll(patience, TimeUnit.MILLISECONDS);
            followUp = item != null;
            if (item == null) {
                // Nothing to send, so send nothing — but say so out loud. See this class's own
                // keepalive note: the write both holds the connection open through whatever is
                // between us and, when it fails, is what tells the loop above to let this
                // connection go on its next check.
                client.sendComment(KEEPALIVE_COMMENT);
                continue;
            }
            if (subscriber.overflowed()) {
                // The S4 backpressure rule: stop here, forwarding nothing enqueued after the
                // drop, and force a reconnect rather than serve a stream with a silent gap.
                break;
            }
            switch (item) {
                case Subscriber.Delivery delivery -> {
                    if (delivery.seq() > skipUpTo) {
                        String data = OutboundJson.eventEnvelope(delivery.seq(), delivery.event()).toString();
                        client.sendData(data, String.valueOf(delivery.seq()));
                    }
                }
                case Subscriber.Clocks clocks ->
                        client.sendEvent(CLOCKS_EVENT, ClockHandler.envelope(clocks.snapshot()).toString());
                // Without an id: a reconnect resumes the game's events, and the chat with GET /api/chat.
                case Subscriber.Said said -> client.sendEvent(CHAT_EVENT, ChatHandler.envelope(said.message()).toString());
            }
        }
    }

    /** {@code null} if absent, blank or no event's number — treated the same as "no history to resume". */
    private static Long parseLastEventId(String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        try {
            long seq = Long.parseLong(header.trim());
            return seq < 0 ? null : seq;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
