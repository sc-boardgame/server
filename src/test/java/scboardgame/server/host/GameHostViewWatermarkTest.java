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
import engine.view.PlayerView;
import java.util.ArrayList;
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
 * S5's Hazard A: {@code GameHost.viewWithWatermark} must always hand back a {@code (view,
 * watermark)} pair read from one atomic {@code Committed} snapshot, so the watermark can never
 * outrun the state the view was actually computed from (which would let a client resume the live
 * stream past an event its bootstrap snapshot never showed — a silent gap).
 *
 * <p>This is tested two ways: a quiescent check that folding the journal up to the reported
 * watermark reproduces exactly the state the view was computed from, and a concurrent version of
 * the same check hammered against a racing writer (the property the S1 concurrency/read-
 * consistency tests already established for {@code currentState()}/{@code viewFor}, extended here
 * to the new bundled read).
 */
class GameHostViewWatermarkTest {

    private final Catalog catalog = CatalogFixtures.m1Stub();
    private final Engine verificationEngine = new EngineImpl(catalog);

    @Test
    void viewAndWatermarkAgreeAtQuiescence() {
        Bootstrap.Provisioned provisioned = Bootstrap.twoPlayerBaseGame(2024L);
        List<PlayerId> seats = provisioned.seats();
        Journal.Seed seed = new Journal.Seed(TreePVector.from(seats), provisioned.ruleset(), provisioned.seed());
        Journal journal = new InMemoryJournal(seed);
        GameHost host = new GameHost(catalog, provisioned.state(), journal);
        try {
            GameDriver.driveOneFullRound(host, verificationEngine, seats);

            for (PlayerId seat : seats) {
                GameHost.ViewSnapshot snapshot = host.viewWithWatermark(seat);
                GameState folded = foldJournalUpTo(seed, journal, snapshot.watermark());
                PlayerView expected = verificationEngine.viewFor(folded, seat);
                assertEquals(expected, snapshot.view(),
                        "the view returned alongside a watermark must equal what folding the journal up to "
                                + "exactly that watermark and re-deriving the view would produce");
            }
        } finally {
            host.close();
        }
    }

    @Test
    void theWatermarkNeverOutrunsTheStateItWasReadWith() throws Exception {
        Bootstrap.Provisioned provisioned = Bootstrap.twoPlayerBaseGame(98765L);
        List<PlayerId> seats = provisioned.seats();
        Journal.Seed seed = new Journal.Seed(TreePVector.from(seats), provisioned.ruleset(), provisioned.seed());
        Journal journal = new InMemoryJournal(seed);
        GameHost host = new GameHost(catalog, provisioned.state(), journal);
        try {
            AtomicBoolean writerDone = new AtomicBoolean(false);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            CountDownLatch startLatch = new CountDownLatch(1);

            int readerCount = 4;
            ExecutorService pool = Executors.newFixedThreadPool(readerCount + 1);
            List<Future<?>> readerFutures = new ArrayList<>();

            for (int r = 0; r < readerCount; r++) {
                readerFutures.add(pool.submit(() -> {
                    try {
                        startLatch.await();
                        while (!writerDone.get()) {
                            for (PlayerId seat : seats) {
                                GameHost.ViewSnapshot snapshot = host.viewWithWatermark(seat);
                                GameState folded = foldJournalUpTo(seed, journal, snapshot.watermark());
                                PlayerView expected = verificationEngine.viewFor(folded, seat);
                                if (!expected.equals(snapshot.view())) {
                                    throw new AssertionError(
                                            "watermark " + snapshot.watermark() + " for " + seat
                                                    + " does not agree with the paired view — Hazard A violated");
                                }
                            }
                        }
                    } catch (Throwable thrown) {
                        failure.compareAndSet(null, thrown);
                        writerDone.set(true);
                    }
                    return null;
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
        } finally {
            host.close();
        }
    }

    /**
     * S5's per-viewer redaction exit-checklist item, exercised through the same seam {@code GET
     * /api/view} calls ({@code GameHost.viewWithWatermark}/{@code viewFor}): each seat's own
     * {@code PlayerView} shows its own hand in full and the other seat's hand only as a count
     * ({@code handSizes}) — {@code PlayerView}'s own "your own hand in full; opponents' hands as
     * counts" contract (docs/architecture.md §6), reused here rather than re-derived.
     */
    @Test
    void perSeatViewShowsOwnHandInFullAndTheOtherSeatOnlyAsACount() {
        Bootstrap.Provisioned provisioned = Bootstrap.twoPlayerBaseGame(31337L);
        List<PlayerId> seats = provisioned.seats();
        PlayerId playerOne = seats.get(0);
        PlayerId playerTwo = seats.get(1);
        Journal journal = new InMemoryJournal(
                new Journal.Seed(TreePVector.from(seats), provisioned.ruleset(), provisioned.seed()));
        GameHost host = new GameHost(catalog, provisioned.state(), journal);
        try {
            GameDriver.driveOneFullRound(host, verificationEngine, seats);

            PlayerView asPlayerOne = host.viewFor(playerOne);
            PlayerView asPlayerTwo = host.viewFor(playerTwo);

            // Own hand: whatever the real, unredacted state says the seat is holding right now.
            int realHandOne = host.currentState().players().get(playerOne).hand().size();
            int realHandTwo = host.currentState().players().get(playerTwo).hand().size();

            assertEquals(realHandOne, asPlayerOne.state().players().get(playerOne).hand().size(),
                    "a seat's own view must show its own hand in full");
            assertEquals(realHandTwo, asPlayerTwo.state().players().get(playerTwo).hand().size(),
                    "a seat's own view must show its own hand in full");

            // The other seat's hand: redacted to empty in `state`, exposed only as an opaque count.
            assertEquals(0, asPlayerOne.state().players().get(playerTwo).hand().size(),
                    "a non-owner's view must never see another seat's hand contents");
            assertEquals(0, asPlayerTwo.state().players().get(playerOne).hand().size(),
                    "a non-owner's view must never see another seat's hand contents");
            assertEquals(Integer.valueOf(realHandTwo), asPlayerOne.handSizes().get(playerTwo),
                    "the redacted hand must still be visible as an opaque count");
            assertEquals(Integer.valueOf(realHandOne), asPlayerTwo.handSizes().get(playerOne),
                    "the redacted hand must still be visible as an opaque count");

            // The watermark side of the bundled read is the same regardless of viewpoint.
            assertEquals(host.viewWithWatermark(playerOne).watermark(), host.viewWithWatermark(playerTwo).watermark());
        } finally {
            host.close();
        }
    }

    /**
     * Folds {@code seed} through {@code Engine.reduce} for every journal entry whose {@code
     * firstSeq <= watermark} — safe because a {@code GameHost} watermark is always exactly some
     * entry's own last seq (assigned atomically with that entry's commit), so no entry can ever
     * straddle it.
     */
    private GameState foldJournalUpTo(Journal.Seed seed, Journal journal, long watermark) {
        GameState folded = GameState.newGame(seed.players(), seed.ruleset(), seed.seed());
        for (Journal.Entry entry : journal.entriesFrom(0)) {
            if (entry.firstSeq() > watermark) {
                break;
            }
            ReduceResult result = verificationEngine.reduce(folded, entry.command());
            ReduceResult.Reduced reduced = assertInstanceOf(ReduceResult.Reduced.class, result,
                    "a journaled command must still reduce cleanly when replayed from the seed record");
            folded = reduced.state();
        }
        return folded;
    }
}
