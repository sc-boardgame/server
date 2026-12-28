package scboardgame.server.stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import engine.catalog.Catalog;
import engine.catalog.CatalogFixtures;
import engine.command.Command;
import engine.state.PlayerId;
import io.javalin.Javalin;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.pcollections.TreePVector;
import scboardgame.server.ServerMain;
import scboardgame.server.auth.InMemorySeats;
import scboardgame.server.auth.Seats;
import scboardgame.server.bootstrap.Bootstrap;
import scboardgame.server.host.GameHost;
import scboardgame.server.host.GameStatus;
import scboardgame.server.host.InMemoryJournal;
import scboardgame.server.host.Journal;
import scboardgame.server.http.HttpErrorHandling;

/**
 * S4's end-to-end proof: real {@code GET /api/events} connections over {@code java.net.http}, no
 * SSE library of our own — parsing the {@code id:}/{@code data:} lines directly off the response
 * body, exactly as the phase doc's test list asks for. Every test drives the underlying {@link
 * GameHost} directly (bypassing {@code POST /api/commands} for speed — {@code HttpServerTest}, S3,
 * already proves the control endpoint itself works over HTTP); this phase's own surface is the
 * observe side, so that's what goes over real sockets here.
 *
 * <p>{@link #SEED} and the generic legal-commands-driven heuristic mirror {@code GameDriver}/{@code
 * HttpServerTest} (S1/S3) — reimplemented locally (rather than reusing the package-private {@code
 * host.GameDriver}) since this test lives in a different package on purpose (stream/SSE glue must
 * not leak into {@code host}).
 */
class SseChannelTest {

    private static final long SEED = 4242L;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    private ServerMain.Running running;
    private TwoPathHarness harness;

    @AfterEach
    void stopServer() {
        if (running != null) {
            running.stop();
        }
        if (harness != null) {
            harness.stop();
        }
    }

    // -- exit checklist: GET /api/events streams id:<seq> + redacted-event JSON for the seat --

    @Test
    void missingBearerTokenIsUnauthorizedBeforeTheSseHandshakeCommits() throws Exception {
        running = ServerMain.start(0, SEED);
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl() + SseChannel.PATH))
                .header("Accept", "text/event-stream")
                .GET()
                .build();

        HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(401, response.statusCode(),
                "a bad/missing token must be rejected with a real 401, not a 200 SSE stream: " + response.body());
    }

    @Test
    void streamsIdAndARedactedEventEnvelopeForTheAuthenticatedSeat() throws Exception {
        running = ServerMain.start(0, SEED);
        PlayerId seat = running.players().get(0);
        String token = running.seats().tokensByPlayer().get(seat);

        Collector collector = openCollector(seat, token);
        try {
            // NOT OPTIONAL, and the reason this test used to hang. A 200 on the SSE handshake does
            // not mean the server has subscribed this connection: SseChannel's connection
            // lifecycle calls GameHost.subscribe first thing, but that runs on Javalin's ASYNC SSE
            // consumer thread, scheduled after the response is committed. A fresh connection sends
            // no Last-Event-ID, so it takes the live-drain path with no replay — anything emitted
            // before that subscribe lands is delivered to nobody.
            //
            // driveOneCommand() below is the only thing that produces an event here (the Setup
            // events fire at server start, before any subscriber exists). Lose the race and its
            // events go nowhere, nothing further drives the game, and the wait below can only
            // expire. The three other tests in this file that drive commands all await the
            // subscription first; this one did not, which is why it alone kept timing out.
            awaitSubscription();

            // A brand-new game immediately begins emitting Setup events (FirstPlayerDetermined,
            // EventDeckAssembled, ...) with no command needed at all yet, but nudge it along in
            // case this catalog/seed variant needs the first command before anything fires.
            driveOneCommand();

            // 20s matches every other wait in this file. Note it was raised from 10s once already,
            // blamed on a loaded runner — that diagnosis was wrong and the bump could not have
            // helped: the failure above is a starved wait, not a slow one, and waiting longer
            // never produces an event that was never sent to this connection.
            Delivery first = waitForFirst(collector, java.time.Duration.ofSeconds(20));
            assertTrue(first.seq() >= 1, "the first delivery must carry a real, positive seq: " + first);
            assertEquals(1, first.envelope().get("apiVersion").asInt());
            assertEquals(first.seq(), first.envelope().get("seq").asLong());
            assertTrue(first.envelope().get("event").isObject(), "the event payload is a JSON object");
            assertTrue(first.envelope().get("event").has("@kind"), "the event is kind-tagged: " + first.envelope());
        } finally {
            collector.close();
        }
    }

    // -- Firefox priming byte: the very first thing written to a fresh, idle connection is a
    // comment, before any event, so a fetch()-based reader that only resolves on a body byte
    // (Firefox) never hangs waiting for a game event that may not come for a while --

    @Test
    void freshIdleConnectionEmitsAPrimingCommentBeforeAnyEvent() throws Exception {
        running = ServerMain.start(0, SEED);
        PlayerId seat = running.players().get(0);
        String token = running.seats().tokensByPlayer().get(seat);

        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl() + SseChannel.PATH))
                .header("Authorization", "Bearer " + token)
                .header("Accept", "text/event-stream")
                .GET()
                .build();
        HttpResponse<InputStream> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, response.statusCode(), "SSE handshake for " + seat + " must succeed");

        // Deliberately never drives a command (unlike the delivery-content test above) — the
        // whole point is to observe a connection with no game event pending at all, the exact
        // shape of "just switched seats, nothing has happened yet" that hung Firefox's fetch().
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            String firstLine = readLineWithTimeout(reader, java.time.Duration.ofSeconds(5));
            assertNotNull(firstLine,
                    "expected a priming SSE comment on an idle connection within 5s, but nothing was written at all");
            assertTrue(firstLine.startsWith(":"),
                    "the very first line written must be an SSE comment (`:` prefix), not a data/id line "
                            + "and not a blank line: got " + firstLine);
        } finally {
            response.body().close();
        }
    }

    // -- divergence + no-leak: StartingHandDrawn (M6.8) is the genuinely viewer-dependent event --

    @Test
    void startingHandDrawnDivergesPerViewerAndLeaksNothingToTheNonOwner() throws Exception {
        running = ServerMain.start(0, SEED);
        List<PlayerId> seats = running.players();
        PlayerId playerOne = seats.get(0);
        PlayerId playerTwo = seats.get(1);

        Collector ownerFeed = openCollector(playerOne, running.seats().tokensByPlayer().get(playerOne));
        Collector otherFeed = openCollector(playerTwo, running.seats().tokensByPlayer().get(playerTwo));
        try {
            awaitSubscription();

            Delivery ownerCopy = driveUntil(ownerFeed,
                    d -> isStartingHandDrawnFor(d, playerOne));
            Delivery sameSeqOnOtherFeed = waitForSeq(otherFeed, ownerCopy.seq(), java.time.Duration.ofSeconds(10));

            JsonNode ownerEvent = ownerCopy.envelope().get("event");
            JsonNode otherEvent = sameSeqOnOtherFeed.envelope().get("event");

            assertEquals("StartingHandDrawn", ownerEvent.get("@kind").asText());
            assertEquals("StartingHandDrawn", otherEvent.get("@kind").asText());
            assertEquals(playerOne.leader(), ownerEvent.get("player").asText());
            assertEquals(playerOne.leader(), otherEvent.get("player").asText());

            // The owner's own feed sees the real hand — a fresh Setup hand is never empty.
            assertTrue(ownerEvent.get("hand").size() > 0,
                    "the owner's own feed must see its real starting hand: " + ownerEvent);

            // The non-owner's feed sees the same seq redacted down to nothing — the no-leak
            // guard: no card identity belonging to another player's still-private hand ever
            // reaches a non-owner's wire feed.
            assertEquals(0, otherEvent.get("hand").size(),
                    "a non-owner must see an empty hand for someone else's StartingHandDrawn: " + otherEvent);
            // The draw-pile COMPOSITION is now hidden from every viewer (count-only redaction):
            // the event carries an opaque `combatCardDrawPileSize`, never a `combatCardDrawPile`
            // array, so no card identity can leak. The size is public/uniform, so the non-owner
            // sees exactly the same count as the owner.
            assertNull(otherEvent.get("combatCardDrawPile"),
                    "the draw-pile array must be absent (count-only redaction): " + otherEvent);
            assertEquals(ownerEvent.get("combatCardDrawPileSize").asInt(),
                    otherEvent.get("combatCardDrawPileSize").asInt(),
                    "combatCardDrawPileSize must be public/uniform across viewers: " + otherEvent);
        } finally {
            ownerFeed.close();
            otherFeed.close();
        }
    }

    // -- ordering: every committed event reaches every subscriber exactly once, in seq order --

    @Test
    void everyCommittedEventReachesBothSubscribersExactlyOnceInSeqOrder() throws Exception {
        running = ServerMain.start(0, SEED);
        List<PlayerId> seats = running.players();

        Collector feedA = openCollector(seats.get(0), running.seats().tokensByPlayer().get(seats.get(0)));
        Collector feedB = openCollector(seats.get(1), running.seats().tokensByPlayer().get(seats.get(1)));
        try {
            awaitSubscription();

            int totalEvents = driveOneFullRound(seats);

            waitUntilSize(feedA, totalEvents, java.time.Duration.ofSeconds(20));
            waitUntilSize(feedB, totalEvents, java.time.Duration.ofSeconds(20));

            List<Long> seqA = seqsOf(feedA);
            List<Long> seqB = seqsOf(feedB);

            assertContiguousAscendingRun(seqA, totalEvents);
            assertContiguousAscendingRun(seqB, totalEvents);
            assertEquals(new HashSet<>(seqA), new HashSet<>(seqB),
                    "both subscribers must observe exactly the same set of seqs");
        } finally {
            feedA.close();
            feedB.close();
        }
    }

    // -- slow consumer: overflow drops the connection without stalling the writer or the other subscriber --

    @Test
    void slowConsumerIsDroppedWithoutStallingTheWriterOrTheHealthySubscriber() throws Exception {
        // Two SseChannel mounts against the *same* GameHost: the production path at the normal
        // default capacity (so the actively-draining healthy subscriber can comfortably absorb an
        // ordinary multi-event batch without itself tripping the flag) and a second, test-only
        // path at capacity 1 for the never-drained connection. Capacity 1 makes overflow
        // deterministic by construction: GameHost's fan-out delivers every event of one batch back
        // to back on the single writer thread with no yield point in between, so the *second*
        // event of any multi-event batch (an obstruction/regrouping cascade — architecture.md
        // §5.1's own example) is guaranteed to find the queue already full, regardless of thread
        // scheduling or real socket backpressure timing.
        harness = new TwoPathHarness(SEED);
        List<PlayerId> seats = harness.players();
        PlayerId healthySeat = seats.get(0);
        PlayerId slowSeat = seats.get(1);

        Collector healthy = openCollector(harness.baseUrl(), SseChannel.PATH, healthySeat, harness.tokenFor(healthySeat));
        CompletableFuture<HttpResponse<String>> slowFuture = openNonDraining(
                harness.baseUrl(), TwoPathHarness.SLOW_PATH, harness.tokenFor(slowSeat));
        try {
            awaitSubscription();

            long start = System.nanoTime();
            int totalEvents = driveOneFullRound(harness.host(), seats);
            long elapsedMillis = (System.nanoTime() - start) / 1_000_000;

            assertTrue(elapsedMillis < 20_000,
                    "the single writer must never stall on a slow/never-drained subscriber, took " + elapsedMillis + "ms");

            // The slow connection must have been dropped (closed) by the server because of the
            // overflow — proven by its HTTP exchange completing (EOF) within a bound, rather than
            // hanging forever as a still-open stream would.
            try {
                slowFuture.get(15, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                fail("the overflowing subscriber's connection should have been closed by the server, "
                        + "but it was still open after 15s");
            }

            // The healthy subscriber, meanwhile, kept receiving everything, unaffected.
            waitUntilSize(healthy, totalEvents, java.time.Duration.ofSeconds(20));
            assertEquals(totalEvents, healthy.deliveries.size(),
                    "the healthy subscriber must receive every event despite the other one overflowing");
        } finally {
            healthy.close();
            slowFuture.cancel(true);
        }
    }

    // -- keepalive: an idle stream still writes, so nothing between the ends reaps it --

    /**
     * A turn-based feed is idle most of the time, and an idle connection carrying no bytes is one a
     * carrier NAT or proxy will reap without telling either end. This is the fix for that: the drain
     * loop waits with a timeout and writes an SSE comment for each one that expires.
     *
     * <p>Mounted with a deliberately tiny keepalive so the test observes several within its own
     * patience; the production period is {@link SseChannel#DEFAULT_KEEPALIVE_MILLIS}. Asserts on
     * COMMENT lines specifically — a comment is invisible to a spec-compliant client (no
     * {@code id:}, no {@code data:}), which is exactly what makes it safe to send at any moment.
     */
    @Test
    void anIdleStreamKeepsWritingCommentsSoNothingInThePathReapsIt() throws Exception {
        harness = new TwoPathHarness(SEED);
        PlayerId seat = harness.players().get(0);

        HttpRequest request = HttpRequest.newBuilder(URI.create(harness.baseUrl() + TwoPathHarness.KEEPALIVE_PATH))
                .header("Authorization", "Bearer " + harness.tokenFor(seat))
                .header("Accept", "text/event-stream")
                .GET()
                .build();
        HttpResponse<InputStream> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, response.statusCode());

        try (BufferedReader reader =
                new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            // No command is ever submitted here: every line this connection produces is a comment.
            List<String> comments = new ArrayList<>();
            long deadline = System.nanoTime() + java.time.Duration.ofSeconds(10).toNanos();
            while (comments.size() < 3 && System.nanoTime() < deadline) {
                String line = readLineWithTimeout(reader, java.time.Duration.ofSeconds(5));
                if (line == null) {
                    break;
                }
                if (line.startsWith(":")) {
                    comments.add(line);
                }
                assertFalse(line.startsWith("data:"), "an idle stream delivered an event: " + line);
                assertFalse(line.startsWith("id:"), "a keepalive must not carry an id — it would move Last-Event-ID");
            }
            assertTrue(
                    comments.size() >= 3,
                    "an idle stream stopped writing after " + comments.size() + " comment(s); "
                            + "before the keepalive it wrote exactly one (the priming comment) and then nothing");
        }
    }

    /** Safari on iPhones can show a message only once more data follows it, and a turn is often the last one for minutes. */
    @Test
    void aCommentFollowsTheLastMessageLongBeforeTheKeepalive() throws Exception {
        harness = new TwoPathHarness(SEED);
        PlayerId seat = harness.players().get(0);
        HttpRequest request = HttpRequest.newBuilder(URI.create(harness.baseUrl() + SseChannel.PATH))
                .header("Authorization", "Bearer " + harness.tokenFor(seat))
                .header("Accept", "text/event-stream")
                .GET()
                .build();
        HttpResponse<InputStream> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofInputStream());

        try (BufferedReader reader =
                new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            assertTrue(readLineWithTimeout(reader, java.time.Duration.ofSeconds(5)).startsWith(":"));
            driveOneCommand(harness.host(), harness.players());
            boolean message = false;
            String line;
            do {
                line = readLineWithTimeout(reader, java.time.Duration.ofSeconds(5));
                message |= line != null && line.startsWith("data:");
            } while (line != null && !(message && line.startsWith(":")));
            assertTrue(message, "the command brought no message");
            assertTrue(line != null, "nothing followed the last message");
        }
    }

    // -- driving helpers (mirrors host.GameDriver's/HttpServerTest's heuristic, reimplemented locally) --

    private void driveOneCommand() {
        driveOneCommand(running.host(), running.players());
    }

    private static void driveOneCommand(GameHost host, List<PlayerId> seats) {
        for (PlayerId seat : seats) {
            List<Command> offered = host.legalCommands(seat);
            if (!offered.isEmpty()) {
                GameHost.SubmitResult result = host.submit(seat, pick(offered));
                if (!(result instanceof GameHost.Accepted)) {
                    fail("a legal command was refused: " + result);
                }
                return;
            }
        }
    }

    /** @return the total number of events committed once a fresh Planning frame (or game-over) is reached. */
    private int driveOneFullRound(List<PlayerId> seats) {
        return driveOneFullRound(running.host(), seats);
    }

    private static int driveOneFullRound(GameHost host, List<PlayerId> seats) {
        boolean sawExecution = false;
        boolean sawRegrouping = false;
        int guard = 20_000;

        while (guard-- > 0) {
            GameStatus status = host.status();
            if (status.phase() == GameStatus.Phase.PLANNING && sawExecution && sawRegrouping) {
                break;
            }
            if (status.phase() == GameStatus.Phase.EXECUTION) {
                sawExecution = true;
            }
            if (status.phase() == GameStatus.Phase.REGROUPING) {
                sawRegrouping = true;
            }
            if (status.phase() == GameStatus.Phase.GAME_OVER) {
                break;
            }

            PlayerId actor = null;
            List<Command> offered = null;
            for (PlayerId seat : seats) {
                List<Command> candidates = host.legalCommands(seat);
                if (!candidates.isEmpty()) {
                    actor = seat;
                    offered = candidates;
                    break;
                }
            }
            if (actor == null) {
                throw new IllegalStateException("stuck: no seat has any legal command at " + status);
            }

            GameHost.SubmitResult result = host.submit(actor, pick(offered));
            if (!(result instanceof GameHost.Accepted)) {
                throw new AssertionError("a command drawn from legalCommands was refused: " + result);
            }
        }

        int totalEvents = 0;
        for (var entry : host.journal().entriesFrom(0)) {
            totalEvents += entry.events().size();
        }
        return totalEvents;
    }

    private static Command pick(List<Command> offered) {
        for (Command c : offered) {
            if (c instanceof Command.PassBuildStep) {
                return c;
            }
        }
        for (Command c : offered) {
            if (c instanceof Command.PassMobilizeStep) {
                return c;
            }
        }
        for (Command c : offered) {
            if (c instanceof Command.ExecuteOrder) {
                return c;
            }
        }
        for (Command c : offered) {
            if (c instanceof Command.DeclineEventCards) {
                return c;
            }
        }
        for (Command c : offered) {
            if (c instanceof Command.DeclineBasePlacement) {
                return c;
            }
        }
        for (Command c : offered) {
            if (isProgressCommand(c)) {
                return c;
            }
        }
        return offered.get(0);
    }

    private static boolean isProgressCommand(Command c) {
        return !(c instanceof Command.DestroyUnit)
                && !(c instanceof Command.DestroyBase)
                && !(c instanceof Command.DestroyTransport)
                && !(c instanceof Command.TakeEventCardOption)
                && !(c instanceof Command.PlayEventCard)
                && !(c instanceof Command.MoveUnit)
                && !(c instanceof Command.TransportUnit)
                && !(c instanceof Command.LiftBase);
    }

    private static boolean isStartingHandDrawnFor(Delivery delivery, PlayerId owner) {
        JsonNode event = delivery.envelope().get("event");
        return event.has("@kind")
                && event.get("@kind").asText().equals("StartingHandDrawn")
                && event.get("player").asText().equals(owner.leader());
    }

    // -- SSE plumbing: a dependency-free id:/data: line parser over java.net.http --

    private record Delivery(long seq, JsonNode envelope) {
    }

    private String baseUrl() {
        return "http://localhost:" + running.port();
    }

    /** Opens a real SSE connection (production path, default capacity) and continuously parses it on a background thread. */
    private Collector openCollector(PlayerId seat, String token) throws Exception {
        return openCollector(baseUrl(), SseChannel.PATH, seat, token);
    }

    /** As above, but against an explicit {@code baseUrl}/{@code path} (used by the two-path overflow harness). */
    private static Collector openCollector(String baseUrl, String path, PlayerId seat, String token) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Authorization", "Bearer " + token)
                .header("Accept", "text/event-stream")
                .GET()
                .build();
        HttpResponse<InputStream> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, response.statusCode(), "SSE handshake for " + seat + " must succeed");
        Collector collector = new Collector(response.body());
        collector.start();
        return collector;
    }

    /**
     * Opens an SSE connection whose body is never incrementally read by this test — the closest a
     * {@code java.net.http} client gets to "a subscriber that stops draining": {@code sendAsync}
     * with a fully-buffering {@code BodyHandler} only completes the returned future once the
     * server closes the connection, which S4's overflow rule is what's supposed to make happen.
     */
    private static CompletableFuture<HttpResponse<String>> openNonDraining(String baseUrl, String path, String token) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Authorization", "Bearer " + token)
                .header("Accept", "text/event-stream")
                .GET()
                .build();
        return CLIENT.sendAsync(request, HttpResponse.BodyHandlers.ofString());
    }

    /** A short, fixed pause for the server's async SSE consumer to actually call {@code GameHost.subscribe} before we flood. */
    private static void awaitSubscription() throws InterruptedException {
        Thread.sleep(300);
    }

    /**
     * Reads one line off {@code reader} bounded by {@code timeout}, returning {@code null} on
     * timeout rather than hanging the test forever — {@link BufferedReader#readLine()} itself has
     * no timeout parameter, so the blocking read is pushed onto a background (daemon-backed common
     * pool) thread and joined with a deadline instead.
     */
    private static String readLineWithTimeout(BufferedReader reader, java.time.Duration timeout) throws Exception {
        CompletableFuture<String> future = CompletableFuture.supplyAsync(() -> {
            try {
                return reader.readLine();
            } catch (IOException e) {
                throw new java.util.concurrent.CompletionException(e);
            }
        });
        try {
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            return null;
        }
    }

    private static final class Collector {
        final List<Delivery> deliveries = new CopyOnWriteArrayList<>();
        private final InputStream in;
        private final Thread thread;
        private volatile boolean stopped = false;

        Collector(InputStream in) {
            this.in = in;
            this.thread = new Thread(this::run, "sse-test-collector");
            thread.setDaemon(true);
        }

        void start() {
            thread.start();
        }

        void close() {
            stopped = true;
            try {
                in.close();
            } catch (IOException ignored) {
                // Expected once we forcibly close a live streaming connection.
            }
        }

        private void run() {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                Long pendingId = null;
                StringBuilder data = new StringBuilder();
                String line;
                while (!stopped && (line = reader.readLine()) != null) {
                    if (line.startsWith("id: ")) {
                        pendingId = Long.parseLong(line.substring(4).trim());
                    } else if (line.startsWith("data: ")) {
                        data.append(line, 6, line.length());
                    } else if (line.isEmpty() && data.length() > 0) {
                        JsonNode envelope = MAPPER.readTree(data.toString());
                        deliveries.add(new Delivery(pendingId, envelope));
                        pendingId = null;
                        data.setLength(0);
                    }
                }
            } catch (IOException ignored) {
                // Connection closed (by us, or by the server on overflow) — expected teardown.
            }
        }
    }

    private static Delivery waitForFirst(Collector collector, java.time.Duration timeout) throws InterruptedException {
        long startedAt = System.nanoTime();
        long deadline = startedAt + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (!collector.deliveries.isEmpty()) {
                return collector.deliveries.get(0);
            }
            Thread.sleep(20);
        }
        // Say what was actually observed. A bare "timed out" cannot distinguish a slow runner from
        // a stream that never opened or one delivering malformed frames, which is the difference
        // between raising this timeout and having a real bug — and it is the question anyone
        // reading a CI failure has to answer first.
        fail("timed out after " + java.time.Duration.ofNanos(System.nanoTime() - startedAt).toMillis()
                + "ms waiting for the first SSE delivery; deliveries seen so far: "
                + collector.deliveries.size());
        throw new AssertionError("unreachable");
    }

    /** Drives one command at a time (via the shared {@code running.host()}) until {@code predicate} is satisfied on {@code collector}. */
    private Delivery driveUntil(Collector collector, java.util.function.Predicate<Delivery> predicate) throws InterruptedException {
        int guard = 2_000;
        while (guard-- > 0) {
            for (Delivery delivery : collector.deliveries) {
                if (predicate.test(delivery)) {
                    return delivery;
                }
            }
            driveOneCommand();
            Thread.sleep(5);
        }
        fail("didn't observe the expected event within the drive guard");
        throw new AssertionError("unreachable");
    }

    private static Delivery waitForSeq(Collector collector, long seq, java.time.Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            for (Delivery delivery : collector.deliveries) {
                if (delivery.seq() == seq) {
                    return delivery;
                }
            }
            Thread.sleep(20);
        }
        fail("timed out waiting for seq " + seq + " on the other feed");
        throw new AssertionError("unreachable");
    }

    private static void waitUntilSize(Collector collector, int size, java.time.Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (collector.deliveries.size() >= size) {
                return;
            }
            Thread.sleep(20);
        }
        fail("timed out waiting for " + size + " deliveries, only got " + collector.deliveries.size());
    }

    private static List<Long> seqsOf(Collector collector) {
        List<Long> seqs = new ArrayList<>();
        for (Delivery delivery : collector.deliveries) {
            seqs.add(delivery.seq());
        }
        return seqs;
    }

    private static void assertContiguousAscendingRun(List<Long> seqs, int expectedCount) {
        assertEquals(expectedCount, seqs.size(), "expected exactly one delivery per committed event, got " + seqs);
        Set<Long> seen = new HashSet<>();
        long previous = 0;
        for (Long seq : seqs) {
            assertTrue(seq > previous, "seqs must arrive strictly increasing: " + seqs);
            assertFalse(seen.contains(seq), "no seq may be delivered twice: " + seqs);
            seen.add(seq);
            previous = seq;
        }
        for (long expected = 1; expected <= expectedCount; expected++) {
            assertTrue(seen.contains(expected), "seq " + expected + " is missing from " + seqs);
        }
    }

    /**
     * A minimal stand-in for {@code ServerMain.start}, used only by the slow-consumer test: it
     * needs two SSE mounts against the <em>same</em> {@link GameHost} with two different
     * subscriber capacities (production-sized for the healthy connection, capacity 1 for the
     * deliberately-never-drained one) — something the single-capacity {@code ServerMain} entry
     * point doesn't (and, for production, shouldn't) expose. Mirrors {@code ServerMain.start}'s own
     * bootstrap wiring exactly, just with {@link SseChannel} mounted twice.
     */
    private static final class TwoPathHarness {

        static final String SLOW_PATH = "/api/events-test-slow";

        /** Mounted with a keepalive short enough for a test to watch several go by. */
        static final String KEEPALIVE_PATH = "/api/events-test-keepalive";

        static final long TEST_KEEPALIVE_MILLIS = 150L;

        private final Javalin app;
        private final GameHost host;
        private final Seats seats;
        private final List<PlayerId> players;

        TwoPathHarness(long seed) {
            Catalog catalog = CatalogFixtures.m1Stub();
            Bootstrap.Provisioned provisioned = Bootstrap.twoPlayerBaseGame(seed);
            Journal journal = new InMemoryJournal(new Journal.Seed(
                    TreePVector.from(provisioned.seats()), provisioned.ruleset(), provisioned.seed()));
            this.host = new GameHost(catalog, provisioned.state(), journal);
            this.seats = InMemorySeats.mint(provisioned.seats());
            this.players = provisioned.seats();

            this.app = Javalin.create(config -> {
                new SseChannel(host, seats, SseChannel.DEFAULT_SUBSCRIBER_CAPACITY, SseChannel.PATH)
                        .register(config.routes);
                new SseChannel(host, seats, 1, SLOW_PATH).register(config.routes);
                new SseChannel(
                                host,
                                seats,
                                SseChannel.DEFAULT_SUBSCRIBER_CAPACITY,
                                KEEPALIVE_PATH,
                                SseChannel.DEFAULT_RETENTION_WINDOW,
                                TEST_KEEPALIVE_MILLIS)
                        .register(config.routes);
                HttpErrorHandling.register(config.routes);
            });
            app.start(0);
        }

        GameHost host() {
            return host;
        }

        List<PlayerId> players() {
            return players;
        }

        String tokenFor(PlayerId player) {
            return seats.tokensByPlayer().get(player);
        }

        String baseUrl() {
            return "http://localhost:" + app.port();
        }

        void stop() {
            app.stop();
            host.close();
        }
    }
}
