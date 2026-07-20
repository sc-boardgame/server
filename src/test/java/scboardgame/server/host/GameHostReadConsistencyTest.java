package scboardgame.server.host;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import engine.Engine;
import engine.EngineImpl;
import engine.catalog.Catalog;
import engine.catalog.CatalogFixtures;
import engine.state.GameState;
import engine.state.PlayerId;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.pcollections.TreePVector;
import scboardgame.server.bootstrap.Bootstrap;

/**
 * The read-consistency test (S1 phase doc): several reader threads continuously call {@code
 * viewFor}/{@code legalCommands}/{@code status} while one writer thread concurrently drives the
 * game forward through {@code submit} — none of these reads ever go through the single writer
 * (architecture.md §2.2), so this proves a reader can never observe a torn/partial state: at
 * every single poll, the {@code GameState} snapshot a reader sees is a complete, internally
 * consistent value the writer fully published via one {@code AtomicReference.set} — never a
 * half-built one.
 *
 * <p>Because {@code GameState} is immutable and {@link java.util.concurrent.atomic.AtomicReference}
 * publishes safely, there is no API by which a reader could literally observe a "partially
 * mutated" record — the property under test is really "every {@code current.get()} a reader ever
 * receives is a fully-formed, self-consistent value", which this asserts three independent ways
 * per poll: {@code GameStatus.of} never throws (a torn/impossible frame stack would surface as an
 * exception there), {@code viewFor} succeeds for both seats, and the snapshot round-trips through
 * Java serialization back to an equal value (a half-published object graph would not).
 */
class GameHostReadConsistencyTest {

    private final Catalog catalog = CatalogFixtures.m1Stub();
    private final Engine verificationEngine = new EngineImpl(catalog);

    @Test
    void concurrentReadsNeverObserveATornOrPartialState() throws Exception {
        Bootstrap.Provisioned provisioned = Bootstrap.twoPlayerBaseGame(31415L);
        List<PlayerId> seats = provisioned.seats();
        Journal journal = new InMemoryJournal(
                new Journal.Seed(TreePVector.from(seats), provisioned.ruleset(), provisioned.seed()));
        GameHost host = new GameHost(catalog, provisioned.state(), journal);
        try {
            AtomicBoolean writerDone = new AtomicBoolean(false);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            CountDownLatch startLatch = new CountDownLatch(1);

            int readerCount = 4;
            ExecutorService pool = Executors.newFixedThreadPool(readerCount + 1);
            List<Future<?>> readerFutures = new java.util.ArrayList<>();

            for (int r = 0; r < readerCount; r++) {
                final int readerIndex = r;
                readerFutures.add(pool.submit(() -> {
                    try {
                        startLatch.await();
                        int reads = 0;
                        while (!writerDone.get()) {
                            GameState snapshot = host.currentState();

                            // 1. GameStatus derivation never throws on whatever snapshot we got.
                            GameStatus status = GameStatus.of(snapshot);
                            assertTrue(!snapshot.flow().stack().isEmpty(), "the flow stack is never empty");
                            assertTrue(status.round() >= 1);

                            // 2. Both seats always get a coherent view (a fresh read of `current`,
                            // possibly a later snapshot than `snapshot` above, but never a torn one).
                            for (PlayerId seat : seats) {
                                host.viewFor(seat);
                            }

                            // 3. Every ~50th read, round-trip the snapshot through Java
                            // serialization: a half-published object graph would fail here.
                            if (reads % 50 == 0) {
                                assertSerializesCleanly(snapshot);
                            }
                            reads++;
                        }
                    } catch (Throwable thrown) {
                        failure.compareAndSet(null, thrown);
                        writerDone.set(true);
                    }
                    return readerIndex;
                }));
            }

            Future<Integer> writerFuture = pool.submit(() -> {
                try {
                    startLatch.await();
                    return GameDriver.driveOneFullRound(host, verificationEngine, seats);
                } catch (Throwable thrown) {
                    failure.compareAndSet(null, thrown);
                    throw thrown;
                } finally {
                    writerDone.set(true);
                }
            });

            startLatch.countDown();
            int submitted = writerFuture.get(60, TimeUnit.SECONDS);
            for (Future<?> readerFuture : readerFutures) {
                readerFuture.get(10, TimeUnit.SECONDS);
            }
            pool.shutdown();

            if (failure.get() != null) {
                throw new AssertionError("a reader or the writer failed", failure.get());
            }
            assertTrue(submitted > 0);
            assertFalse(host.currentState().flow().stack().isEmpty());
        } finally {
            host.close();
        }
    }

    private static void assertSerializesCleanly(GameState state) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(state);
        }
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            GameState restored = (GameState) in.readObject();
            assertTrue(state.equals(restored), "a snapshot read mid-writer must always be a complete, self-consistent value");
        }
    }
}
