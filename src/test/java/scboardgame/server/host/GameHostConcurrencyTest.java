package scboardgame.server.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import engine.Engine;
import engine.EngineImpl;
import engine.ReduceResult;
import engine.catalog.Catalog;
import engine.catalog.CatalogFixtures;
import engine.command.Command;
import engine.state.GameState;
import engine.state.PlayerId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.pcollections.TreePVector;
import scboardgame.server.bootstrap.Bootstrap;
import scboardgame.server.persistence.JournalBackends;

/**
 * The ordering/concurrency test (S1 phase doc): several threads hammer {@code GameHost.submit}
 * concurrently, from the very first command of a brand-new game. The game's own turn-based rules
 * mean at most one thread's submission is ever legal at a given instant — most concurrent guesses
 * race and lose, coming back {@code Refused} — but that contention is exactly the point: it proves
 * the single writer serializes real concurrent callers correctly, with no torn/duplicated/lost
 * seq assignment, regardless of how many threads are simultaneously trying.
 *
 * <p>Two independent properties are checked once the concurrent drive completes a full round:
 * the journal's {@code seq} runs are contiguous with no gaps or overlaps, and replaying the
 * journal from {@code Bootstrap}'s own seed record through a fresh {@code Engine} reproduces
 * {@code GameHost.currentState()} exactly — the thing that would fail if any event were ever lost,
 * duplicated, or interleaved out of order.
 *
 * <p><b>Parameterized over the {@link Journal} backend by persistence P2</b> (plan.md P2 "Tests to
 * write": "Re-run the existing concurrency test against {@code PostgresJournal} — parameterize; do
 * not duplicate"). These two properties are precisely the ones most at risk from a network-backed
 * append: a transient failure that burned a seq range would break the first, and a lost or
 * double-appended batch would break the second. Running the identical body against both backends is
 * worth far more than a second, subtly-different copy of it.
 *
 * <p>The {@code IN_MEMORY} case runs everywhere. The {@code POSTGRES} case <b>skips</b> where Docker
 * is unavailable — see {@link JournalBackends}.
 */
class GameHostConcurrencyTest {

    private final Catalog catalog = CatalogFixtures.m1Stub();

    /** The backends this test runs against. Named so a skip in the report says which one skipped. */
    static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> backends() {
        return java.util.stream.Stream.of(
                org.junit.jupiter.params.provider.Arguments.of("IN_MEMORY",
                        (Function<Journal.Seed, Journal>) InMemoryJournal::new),
                org.junit.jupiter.params.provider.Arguments.of("POSTGRES",
                        (Function<Journal.Seed, Journal>) JournalBackends::postgresJournalOrSkip));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("backends")
    void concurrentSubmissionsYieldOneGapFreeTotalOrderThatTheJournalCanReproduce(
            String backendName, Function<Journal.Seed, Journal> backend) throws Exception {
        Bootstrap.Provisioned provisioned = Bootstrap.twoPlayerBaseGame(777L);
        List<PlayerId> seats = provisioned.seats();
        Journal.Seed seed = new Journal.Seed(TreePVector.from(seats), provisioned.ruleset(), provisioned.seed());
        // For POSTGRES this provisions + acquires a real game and returns a PostgresJournal, or
        // aborts the test as SKIPPED if Docker is unavailable. Everything below is backend-agnostic.
        Journal journal = backend.apply(seed);
        GameHost host = new GameHost(catalog, provisioned.state(), journal);
        try {
            int threadCount = 8;
            AtomicBoolean sawExecution = new AtomicBoolean(false);
            AtomicBoolean sawRegrouping = new AtomicBoolean(false);
            AtomicBoolean done = new AtomicBoolean(false);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            CountDownLatch startLatch = new CountDownLatch(1);

            ExecutorService pool = Executors.newFixedThreadPool(threadCount);
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < threadCount; t++) {
                futures.add(pool.submit(() -> {
                    try {
                        startLatch.await();
                        int guard = 20_000;
                        while (!done.get() && guard-- > 0) {
                            GameStatus status = host.status();
                            if (status.phase() == GameStatus.Phase.EXECUTION) {
                                sawExecution.set(true);
                            }
                            if (status.phase() == GameStatus.Phase.REGROUPING) {
                                sawRegrouping.set(true);
                            }
                            if (status.phase() == GameStatus.Phase.PLANNING
                                    && sawExecution.get() && sawRegrouping.get()) {
                                done.set(true);
                                break;
                            }
                            if (status.phase() == GameStatus.Phase.GAME_OVER) {
                                // A real conquest-point Victory can legitimately fire before a
                                // full round closes for some seeds/layouts (see GameDriver's own
                                // note) — a valid terminal state for this pipeline-correctness
                                // test, not a stuck drive.
                                done.set(true);
                                break;
                            }
                            for (PlayerId seat : seats) {
                                List<Command> offered = host.legalCommands(seat);
                                if (offered.isEmpty()) {
                                    continue;
                                }
                                Command chosen = GameDriver.pick(offered);
                                host.submit(seat, chosen); // Accepted or Refused, both fine here.
                                break;
                            }
                        }
                    } catch (Throwable thrown) {
                        failure.compareAndSet(null, thrown);
                        done.set(true);
                    }
                    return null;
                }));
            }
            startLatch.countDown();
            for (Future<?> future : futures) {
                future.get(60, TimeUnit.SECONDS);
            }
            pool.shutdown();

            if (failure.get() != null) {
                throw new AssertionError("a racing thread failed", failure.get());
            }
            assertTrue(done.get(),
                    "the concurrent drive should have completed a full round or reached a real game-over");

            List<Journal.Entry> entries = journal.entriesFrom(0);
            assertTrue(entries.size() > 0, "at least one command must have been accepted");

            // Property 1: one gap-free, non-overlapping total seq order across every racing thread.
            long expectedNextSeq = 1;
            for (Journal.Entry entry : entries) {
                assertEquals(expectedNextSeq, entry.firstSeq(),
                        "journal entries must be contiguous with no gaps or overlaps, even under concurrent submission");
                expectedNextSeq += entry.events().size();
            }

            // Property 2: no event was lost or duplicated — replaying the journal from the seed
            // record reproduces the live `current` state exactly.
            Engine verificationEngine = new EngineImpl(catalog);
            GameState folded = GameState.newGame(seed.players(), seed.ruleset(), seed.seed());
            for (Journal.Entry entry : entries) {
                ReduceResult result = verificationEngine.reduce(folded, entry.command());
                ReduceResult.Reduced reduced = assertInstanceOf(ReduceResult.Reduced.class, result,
                        "a journaled command must still reduce cleanly when replayed from the seed record");
                assertEquals(entry.events(), reduced.events(),
                        "replaying a journaled command must reproduce exactly the events it was recorded with");
                folded = reduced.state();
            }
            assertEquals(host.currentState(), folded,
                    "folding the journal from the seed must reproduce the live current state exactly");

            // Property 3, for a database-backed journal only: re-check properties 1 and 2 against
            // the ROWS, not the in-memory mirror. Both assertions above read
            // `journal.entriesFrom(0)`, a list PostgresJournal maintains itself and which is
            // structurally identical to InMemoryJournal's — so on its own this parameter would pass
            // unchanged even if every row landed at the wrong seq, or if no event row were ever
            // written. Reading the rows back is the only thing that makes running this test against
            // Postgres worth more than running it twice in memory. No-op for IN_MEMORY.
            JournalBackends.verifyPersistedTotalOrder(journal);
        } finally {
            host.close();
        }
    }
}
