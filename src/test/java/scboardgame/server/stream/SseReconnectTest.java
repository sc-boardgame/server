package scboardgame.server.stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.pcollections.TreePVector;
import scboardgame.server.auth.InMemorySeats;
import scboardgame.server.auth.Seats;
import scboardgame.server.bootstrap.Bootstrap;
import scboardgame.server.host.GameHost;
import scboardgame.server.host.GameStatus;
import scboardgame.server.host.InMemoryJournal;
import scboardgame.server.host.Journal;
import scboardgame.server.http.HttpErrorHandling;
import scboardgame.server.http.ViewHandler;

/**
 * S5's two boundary hazards, proven end-to-end over real {@code java.net.http} SSE connections
 * (no library of our own, mirroring {@code SseChannelTest}'s S4 approach):
 *
 * <ul>
 *   <li><b>Hazard B (exact catch-up):</b> a client that drops and reconnects with {@code
 *       Last-Event-ID} gets exactly the events it missed, in order, with none duplicated and none
 *       skipped — including when another command commits concurrently with the reconnect
 *       handshake itself;
 *   <li><b>the retention window:</b> a client too far behind gets the {@code bootstrap-required}
 *       control signal instead of a silent gap, and resuming from {@code GET /api/view}'s own
 *       watermark afterward is itself gap-free.
 * </ul>
 *
 * <p>Uses a local harness (like {@code SseChannelTest}'s {@code TwoPathHarness}) rather than
 * {@code ServerMain} directly, since these tests need to shrink {@link SseChannel}'s S5 retention
 * window to force the past-window path deterministically — something {@code ServerMain}'s single
 * fixed-default wiring doesn't expose (and, for production, shouldn't).
 */
class SseReconnectTest {

    private static final long SEED = 4242L;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    private Harness harness;

    @AfterEach
    void stopServer() {
        if (harness != null) {
            harness.stop();
        }
    }

    @Test
    void reconnectingWithLastEventIdResumesExactlyTheMissedEventsInOrderWithNoDuplicatesOrGaps() throws Exception {
        harness = new Harness(SEED, SseChannel.DEFAULT_SUBSCRIBER_CAPACITY, SseChannel.DEFAULT_RETENTION_WINDOW);
        List<PlayerId> seats = harness.players();
        PlayerId seat = seats.get(0);
        String token = harness.tokenFor(seat);

        Collector first = openCollector(seat, token, null);
        long lastSeen;
        try {
            awaitSubscription();
            driveSeveralCommands(3);
            waitUntilAtLeast(first, 1, Duration.ofSeconds(10));
            lastSeen = maxSeq(first);
        } finally {
            first.close();
        }

        // Missed while disconnected.
        driveSeveralCommands(4);
        long watermarkBeforeReconnect = harness.host().watermark();

        Collector resumed = openCollector(seat, token, lastSeen);
        try {
            waitUntilAtLeast(resumed, (int) (watermarkBeforeReconnect - lastSeen), Duration.ofSeconds(10));
            List<Long> resumedSeqs = seqsOf(resumed);
            assertContiguousAscendingRunStartingJustAfter(resumedSeqs, lastSeen, watermarkBeforeReconnect);

            // Still live afterward: further commits keep arriving with no gap from the resume point.
            driveSeveralCommands(2);
            long finalWatermark = harness.host().watermark();
            waitUntilAtLeast(resumed, (int) (finalWatermark - lastSeen), Duration.ofSeconds(10));
            assertContiguousAscendingRunStartingJustAfter(seqsOf(resumed), lastSeen, finalWatermark);
        } finally {
            resumed.close();
        }
    }

    @Test
    void aCommandCommittingDuringTheReconnectHandshakeIsNeitherDroppedNorDuplicated() throws Exception {
        harness = new Harness(SEED, SseChannel.DEFAULT_SUBSCRIBER_CAPACITY, SseChannel.DEFAULT_RETENTION_WINDOW);
        List<PlayerId> seats = harness.players();
        PlayerId seat = seats.get(0);
        String token = harness.tokenFor(seat);

        Collector first = openCollector(seat, token, null);
        long lastSeen;
        try {
            awaitSubscription();
            driveSeveralCommands(2);
            waitUntilAtLeast(first, 1, Duration.ofSeconds(10));
            lastSeen = maxSeq(first);
        } finally {
            first.close();
        }

        // A racer thread commits more commands concurrently with the reconnect handshake below —
        // exercising the exact boundary Hazard B's subscribe-then-backfill ordering is designed to
        // survive regardless of precisely how the race lands (see SseChannel's own handle() note).
        CountDownLatch racerDone = new CountDownLatch(1);
        Thread racer = new Thread(() -> {
            try {
                driveSeveralCommands(3);
            } finally {
                racerDone.countDown();
            }
        }, "reconnect-race-writer");
        racer.start();

        Collector resumed = openCollector(seat, token, lastSeen);
        try {
            racerDone.await();
            // Let the game run to completion so the final watermark is stable.
            driveOneFullRound(seats);
            long finalWatermark = harness.host().watermark();
            waitUntilAtLeast(resumed, (int) (finalWatermark - lastSeen), Duration.ofSeconds(20));

            List<Long> resumedSeqs = seqsOf(resumed);
            assertContiguousAscendingRunStartingJustAfter(resumedSeqs, lastSeen, finalWatermark);
        } finally {
            resumed.close();
        }
    }

    @Test
    void pastTheRetentionWindowSignalsReBootstrapAndResumingFromTheViewWatermarkIsGapFree() throws Exception {
        // A tiny retention window (2 events) makes the past-window path deterministic without
        // needing to actually commit thousands of events.
        harness = new Harness(SEED, SseChannel.DEFAULT_SUBSCRIBER_CAPACITY, 2);
        List<PlayerId> seats = harness.players();
        PlayerId seat = seats.get(0);
        String token = harness.tokenFor(seat);

        Collector first = openCollector(seat, token, null);
        long lastSeen;
        try {
            awaitSubscription();
            driveSeveralCommands(1);
            waitUntilAtLeast(first, 1, Duration.ofSeconds(10));
            lastSeen = maxSeq(first);
        } finally {
            first.close();
        }

        // Advance well past the 2-event retention window.
        driveSeveralCommands(6);

        HttpResponse<String> reconnectResponse = openSyncWithLastEventId(seat, token, lastSeen);
        assertEquals(200, reconnectResponse.statusCode(), reconnectResponse.body());
        Frame bootstrapFrame = parseSingleSseFrame(reconnectResponse.body());
        assertEquals(SseChannel.BOOTSTRAP_REQUIRED_EVENT, bootstrapFrame.event(),
                "a past-window reconnect must get the distinct re-bootstrap control event, not a silent gap or a "
                        + "normal event delivery: " + reconnectResponse.body());
        JsonNode bootstrapPayload = MAPPER.readTree(bootstrapFrame.data());
        assertEquals(1, bootstrapPayload.get("apiVersion").asInt());
        assertTrue(bootstrapPayload.has("watermark"));

        // GET /api/view gives a consistent snapshot + watermark w...
        HttpResponse<String> viewResponse = CLIENT.send(
                HttpRequest.newBuilder(URI.create(harness.baseUrl() + ViewHandler.PATH))
                        .header("Authorization", "Bearer " + token)
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, viewResponse.statusCode(), viewResponse.body());
        JsonNode viewBody = MAPPER.readTree(viewResponse.body());
        long w = viewBody.get("seq").asLong();
        assertTrue(viewBody.get("view").isObject());

        // ...and resuming from w onward yields no gap: every subsequent commit still arrives.
        Collector resumedFromView = openCollector(seat, token, w);
        try {
            // Like every other collector here: subscribe before committing, or a late subscribe
            // lands past the 2-event window and gets a re-bootstrap instead of the events.
            awaitSubscription();
            driveSeveralCommands(3);
            long finalWatermark = harness.host().watermark();
            waitUntilAtLeast(resumedFromView, (int) (finalWatermark - w), Duration.ofSeconds(10));
            assertContiguousAscendingRunStartingJustAfter(seqsOf(resumedFromView), w, finalWatermark);
        } finally {
            resumedFromView.close();
        }
    }

    // -- driving helpers (mirrors SseChannelTest's own local re-implementation of GameDriver's heuristic) --

    private void driveSeveralCommands(int count) {
        for (int i = 0; i < count; i++) {
            driveOneCommand(harness.host(), harness.players());
        }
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

    private int driveOneFullRound(List<PlayerId> seats) {
        GameHost host = harness.host();
        boolean sawExecution = false;
        boolean sawRegrouping = false;
        int guard = 20_000;
        int submitted = 0;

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
            submitted++;
        }
        return submitted;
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

    // -- assertion helpers --

    private static void assertContiguousAscendingRunStartingJustAfter(List<Long> seqs, long lastSeen, long watermark) {
        int expectedCount = (int) (watermark - lastSeen);
        assertEquals(expectedCount, seqs.size(),
                "expected exactly the missed events (" + (lastSeen + 1) + ".." + watermark + "), got " + seqs);
        Set<Long> seen = new HashSet<>();
        long previous = lastSeen;
        for (Long seq : seqs) {
            assertTrue(seq > previous, "resumed seqs must arrive strictly increasing, starting just after "
                    + lastSeen + ": " + seqs);
            assertFalse(seen.contains(seq), "no seq may be delivered twice on resume: " + seqs);
            seen.add(seq);
            previous = seq;
        }
        for (long expected = lastSeen + 1; expected <= watermark; expected++) {
            assertTrue(seen.contains(expected), "seq " + expected + " is missing from the resumed stream: " + seqs);
        }
    }

    // -- SSE plumbing: id:/event:/data: line parsing over java.net.http, extended from SseChannelTest for S5 --

    private record Frame(String event, Long id, String data) {
    }

    private String baseUrl() {
        return harness.baseUrl();
    }

    private Collector openCollector(PlayerId seat, String token, Long lastEventId) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl() + SseChannel.PATH))
                .header("Authorization", "Bearer " + token)
                .header("Accept", "text/event-stream");
        if (lastEventId != null) {
            builder.header("Last-Event-ID", String.valueOf(lastEventId));
        }
        HttpResponse<InputStream> response = CLIENT.send(builder.GET().build(), HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, response.statusCode(), "SSE handshake for " + seat + " must succeed");
        Collector collector = new Collector(response.body());
        collector.start();
        return collector;
    }

    /** A synchronous (non-streaming) connection — used for the past-window case, which closes right away. */
    private HttpResponse<String> openSyncWithLastEventId(PlayerId seat, String token, long lastEventId) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl() + SseChannel.PATH))
                .header("Authorization", "Bearer " + token)
                .header("Accept", "text/event-stream")
                .header("Last-Event-ID", String.valueOf(lastEventId))
                .GET()
                .build();
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static Frame parseSingleSseFrame(String body) {
        String eventName = null;
        Long id = null;
        StringBuilder data = new StringBuilder();
        for (String line : body.split("\n", -1)) {
            if (line.startsWith("event: ")) {
                eventName = line.substring(7).trim();
            } else if (line.startsWith("id: ")) {
                id = Long.parseLong(line.substring(4).trim());
            } else if (line.startsWith("data: ")) {
                data.append(line, 6, line.length());
            }
        }
        if (eventName == null && data.length() == 0) {
            fail("expected at least one SSE frame in: " + body);
        }
        return new Frame(eventName, id, data.toString());
    }

    private static void awaitSubscription() throws InterruptedException {
        Thread.sleep(300);
    }

    private static final class Collector {
        final List<Delivery> deliveries = new CopyOnWriteArrayList<>();
        private final InputStream in;
        private final Thread thread;
        private volatile boolean stopped = false;

        record Delivery(long seq, JsonNode envelope) {
        }

        Collector(InputStream in) {
            this.in = in;
            this.thread = new Thread(this::run, "sse-reconnect-test-collector");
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
                String pendingEvent = null;
                StringBuilder data = new StringBuilder();
                String line;
                while (!stopped && (line = reader.readLine()) != null) {
                    if (line.startsWith("id: ")) {
                        pendingId = Long.parseLong(line.substring(4).trim());
                    } else if (line.startsWith("event: ")) {
                        pendingEvent = line.substring(7).trim();
                    } else if (line.startsWith("data: ")) {
                        data.append(line, 6, line.length());
                    } else if (line.isEmpty() && data.length() > 0) {
                        // Only ordinary (default "message") deliveries carry a seq this collector
                        // tracks — a bootstrap-required control frame is a different shape
                        // entirely and is asserted on separately via the synchronous path.
                        if (pendingEvent == null && pendingId != null) {
                            JsonNode envelope = MAPPER.readTree(data.toString());
                            deliveries.add(new Delivery(pendingId, envelope));
                        }
                        pendingId = null;
                        pendingEvent = null;
                        data.setLength(0);
                    }
                }
            } catch (IOException ignored) {
                // Connection closed (by us, or by the server) — expected teardown.
            }
        }
    }

    private static long maxSeq(Collector collector) {
        long max = 0;
        for (Collector.Delivery delivery : collector.deliveries) {
            max = Math.max(max, delivery.seq());
        }
        return max;
    }

    private static List<Long> seqsOf(Collector collector) {
        List<Long> seqs = new java.util.ArrayList<>();
        for (Collector.Delivery delivery : collector.deliveries) {
            seqs.add(delivery.seq());
        }
        return seqs;
    }

    private static void waitUntilAtLeast(Collector collector, int size, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (collector.deliveries.size() >= size) {
                return;
            }
            Thread.sleep(20);
        }
        fail("timed out waiting for " + size + " deliveries, only got " + collector.deliveries.size()
                + ": " + seqsOf(collector));
    }

    /**
     * A minimal stand-in for {@code ServerMain.start} (mirrors {@code SseChannelTest}'s own
     * {@code TwoPathHarness}), except it also wires {@link ViewHandler} and exposes an explicit S5
     * retention window so a test can shrink it to force the past-window path deterministically.
     */
    private static final class Harness {

        private final Javalin app;
        private final GameHost host;
        private final Seats seats;
        private final List<PlayerId> players;

        Harness(long seed, int subscriberCapacity, int retentionWindow) {
            Catalog catalog = CatalogFixtures.m1Stub();
            Bootstrap.Provisioned provisioned = Bootstrap.twoPlayerBaseGame(seed);
            Journal journal = new InMemoryJournal(new Journal.Seed(
                    TreePVector.from(provisioned.seats()), provisioned.ruleset(), provisioned.seed()));
            this.host = new GameHost(catalog, provisioned.state(), journal);
            this.seats = InMemorySeats.mint(provisioned.seats());
            this.players = provisioned.seats();

            this.app = Javalin.create(config -> {
                new ViewHandler(host, seats).register(config.routes);
                new SseChannel(host, seats, subscriberCapacity, SseChannel.PATH, retentionWindow)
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
