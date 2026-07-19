package scboardgame.server.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import engine.Engine;
import engine.EngineImpl;
import engine.ReduceResult;
import engine.catalog.Catalog;
import engine.catalog.CatalogFixtures;
import engine.command.Command;
import engine.state.GameState;
import engine.state.PlayerId;
import engine.state.Ruleset;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pcollections.HashTreePSet;
import org.pcollections.TreePVector;
import scboardgame.server.bootstrap.Bootstrap;

/**
 * S6's durability proof: {@link DurableJournal} backs {@link GameHost} exactly like {@link
 * InMemoryJournal} did (S1), plus it's actually durable — a fresh process (a new {@code
 * DurableJournal}/{@code GameHost} pair, never sharing an in-memory object with the one that wrote
 * the file) can rebuild an identical {@code current} by folding the file alone, with the seq
 * counter resuming correctly (Hazard A) — and an optional {@link GameSnapshot} is honestly treated
 * as a fold-<em>shortcut</em>, never a substitute for the journal (Hazard B).
 */
class DurableJournalTest {

    private final Catalog catalog = CatalogFixtures.m1Stub();
    private final Engine verificationEngine = new EngineImpl(catalog);

    @Test
    void foldingTheDurableJournalFromNewGameReproducesTheLiveCurrentStateExactly(@TempDir Path dir) {
        Path journalFile = dir.resolve("journal.jsonl");
        Journal.Seed seed = new Journal.Seed(
                TreePVector.from(List.of(Bootstrap.PLAYER_ONE, Bootstrap.PLAYER_TWO)),
                new Ruleset(false, HashTreePSet.empty()),
                555L);
        List<PlayerId> seats = List.copyOf(seed.players());
        GameState initial = GameState.newGame(seed.players(), seed.ruleset(), seed.seed());

        DurableJournal journal = DurableJournal.create(journalFile, seed);
        GameHost host = new GameHost(catalog, initial, journal);
        try {
            GameDriver.driveOneFullRound(host, verificationEngine, seats);

            DurableJournal.Loaded loaded = DurableJournal.load(journalFile, verificationEngine);

            assertEquals(host.currentState(), loaded.current(),
                    "folding the durable journal file from newGame + reduce must reproduce the live current state exactly");
            assertEquals(host.watermark() + 1, loaded.nextSeq(),
                    "the fold's resume seq must be exactly one past the live watermark");
            assertTrue(loaded.journal().size() > 0, "at least one command must have been recorded");
        } finally {
            host.close();
        }
    }

    @Test
    void restartingFromThePersistedJournalRebuildsIdenticalStateAndResumesTheSeqCounterWithNoCollisionOrGap(
            @TempDir Path dir) throws Exception {
        Path journalFile = dir.resolve("journal.jsonl");
        // Seed 4242L is the one S1/S3 already pinned (GameHostWalkingSkeletonTest, HttpServerTest):
        // it completes a clean full round with no early Normal Victory, so both seats are
        // guaranteed to still have a legal command available once the "restarted" host is up —
        // this test's own seq-resumes-correctly assertion needs a live game to submit into, not a
        // legitimately-reached GameOverFrame (where every command is refused by design).
        Journal.Seed seed = new Journal.Seed(
                TreePVector.from(List.of(Bootstrap.PLAYER_ONE, Bootstrap.PLAYER_TWO)),
                new Ruleset(false, HashTreePSet.empty()),
                4242L);
        List<PlayerId> seats = List.copyOf(seed.players());
        GameState initial = GameState.newGame(seed.players(), seed.ruleset(), seed.seed());

        // Phase 1: "the running server" — provision, play Setup + a round, then simulate a crash
        // by simply never calling close() on the journal's file handle in an orderly way (the
        // durable append already fsync'd every commit, so there's nothing to flush on close).
        GameHost before = new GameHost(catalog, initial, DurableJournal.create(journalFile, seed));
        GameState preRestartState;
        long preRestartWatermark;
        try {
            GameDriver.driveOneFullRound(before, verificationEngine, seats);
            preRestartState = before.currentState();
            preRestartWatermark = before.watermark();
        } finally {
            before.close();
        }

        // Phase 2: "restart" — a brand-new GameHost, loaded from nothing but the persisted file.
        DurableJournal.Loaded loaded = DurableJournal.load(journalFile, verificationEngine);
        GameHost after = new GameHost(catalog, verificationEngine, loaded.current(), loaded.journal());
        try {
            assertEquals(preRestartState, after.currentState(),
                    "a restarted GameHost must rebuild exactly the pre-restart current state");
            assertEquals(preRestartWatermark, after.watermark(),
                    "a restarted GameHost's watermark must resume exactly where the pre-restart one left off");
            assertEquals(preRestartWatermark + 1, loaded.nextSeq());

            // The next submitted command must get the right seq: no collision with anything the
            // old process already committed, and no gap either.
            PlayerId actor = null;
            Command chosen = null;
            for (PlayerId seat : seats) {
                List<Command> offered = after.legalCommands(seat);
                if (!offered.isEmpty()) {
                    actor = seat;
                    chosen = GameDriver.pick(offered);
                    break;
                }
            }
            assertTrue(actor != null, "the restarted host must offer at least one legal command");
            GameHost.SubmitResult result = after.submit(actor, chosen);
            GameHost.Accepted accepted = assertInstanceOf(GameHost.Accepted.class, result,
                    "a command drawn from legalCommands on the restarted host must be accepted");
            assertEquals(preRestartWatermark + 1, accepted.firstSeq(),
                    "the first command submitted after restart must resume the seq counter with no gap or collision");

            List<Journal.Entry> allEntries = after.journal().entriesFrom(0);
            Journal.Entry lastBeforeRestart = allEntries.get(allEntries.size() - 2);
            Journal.Entry firstAfterRestart = allEntries.get(allEntries.size() - 1);
            assertEquals(preRestartWatermark, lastBeforeRestart.firstSeq() + lastBeforeRestart.events().size() - 1);
            assertEquals(preRestartWatermark + 1, firstAfterRestart.firstSeq());
        } finally {
            after.close();
        }
    }

    @Test
    void aSnapshotRoundTripsAndTheFoldedJournalTailWinsOverAStaleSnapshot(@TempDir Path dir) {
        Path journalFile = dir.resolve("journal.jsonl");
        Path snapshotFile = dir.resolve("snapshot.bin");
        Journal.Seed seed = new Journal.Seed(
                TreePVector.from(List.of(Bootstrap.PLAYER_ONE, Bootstrap.PLAYER_TWO)),
                new Ruleset(false, HashTreePSet.empty()),
                2468L);
        List<PlayerId> seats = List.copyOf(seed.players());
        GameState initial = GameState.newGame(seed.players(), seed.ruleset(), seed.seed());

        GameHost host = new GameHost(catalog, initial, DurableJournal.create(journalFile, seed));
        try {
            // Play a handful of commands, then force a snapshot at that point.
            driveSomeCommands(host, seats, 3);
            GameState atSnapshot = host.currentState();
            long snapshotWatermark = host.watermark();
            GameSnapshot snapshot = new GameSnapshot(snapshotWatermark, atSnapshot);
            GameSnapshot.writeTo(snapshotFile, snapshot);

            // Round trip: reading it back must equal exactly what was written.
            Optional<GameSnapshot> readBack = GameSnapshot.readIfPresent(snapshotFile);
            assertTrue(readBack.isPresent());
            assertEquals(snapshot.watermark(), readBack.get().watermark());
            assertEquals(snapshot.state(), readBack.get().state());

            // Now play MORE commands — the snapshot on disk is now stale (behind the journal).
            driveOneFullRoundOrGuarded(host, seats);
            GameState fullyCurrent = host.currentState();
            long fullWatermark = host.watermark();
            assertNotEquals(snapshotWatermark, fullWatermark,
                    "the drive must have actually advanced the game past the snapshot's watermark");

            // Loading WITHOUT the snapshot: full fold from scratch — the baseline "truth" answer.
            DurableJournal.Loaded withoutSnapshot = DurableJournal.load(journalFile, verificationEngine);
            assertEquals(fullyCurrent, withoutSnapshot.current());

            // Loading WITH the (now-stale) snapshot: the shortcut must fold the journal TAIL past
            // the snapshot's watermark on top of it, arriving at the exact same full-truth answer —
            // never just the frozen, stale snapshot state itself.
            DurableJournal.Loaded withSnapshot =
                    DurableJournal.load(journalFile, Optional.of(readBack.get()), verificationEngine);
            assertEquals(fullyCurrent, withSnapshot.current(),
                    "loading with a stale snapshot must still reproduce the full, current journal-folded truth");
            assertNotEquals(snapshot.state(), withSnapshot.current(),
                    "the loaded state must not be the frozen, stale snapshot state — the journal tail must win");
            assertEquals(withoutSnapshot.current(), withSnapshot.current(),
                    "the snapshot must only ever be a fold-shortcut: folding with or without it must agree");
            assertEquals(withoutSnapshot.nextSeq(), withSnapshot.nextSeq());
        } finally {
            host.close();
        }
    }

    /** Drives exactly {@code count} accepted commands (fewer than a full round, so it never terminates the drive itself). */
    private void driveSomeCommands(GameHost host, List<PlayerId> seats, int count) {
        int accepted = 0;
        int guard = 5_000;
        while (accepted < count && guard-- > 0) {
            for (PlayerId seat : seats) {
                List<Command> offered = host.legalCommands(seat);
                if (offered.isEmpty()) {
                    continue;
                }
                Command chosen = GameDriver.pick(offered);
                GameHost.SubmitResult result = host.submit(seat, chosen);
                if (result instanceof GameHost.Accepted) {
                    accepted++;
                }
                break;
            }
        }
        assertTrue(accepted == count, "expected to drive exactly " + count + " accepted commands");
    }

    private void driveOneFullRoundOrGuarded(GameHost host, List<PlayerId> seats) {
        GameDriver.driveOneFullRound(host, verificationEngine, seats);
    }
}
