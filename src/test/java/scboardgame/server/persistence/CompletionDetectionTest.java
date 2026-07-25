package scboardgame.server.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import engine.Engine;
import engine.EngineImpl;
import engine.catalog.Catalog;
import engine.catalog.CatalogExporter;
import engine.catalog.CatalogFixtures;
import engine.state.GameState;
import engine.state.PlayerId;
import engine.state.Ruleset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pcollections.HashTreePSet;
import org.pcollections.TreePVector;
import scboardgame.server.bootstrap.Bootstrap;
import scboardgame.server.host.GameDriver;
import scboardgame.server.host.GameHost;
import scboardgame.server.host.GameStatus;
import scboardgame.server.host.Journal;

/**
 * Completion detection (persistence/plan.md P2 task 8): the {@code game} row is stamped {@code
 * COMPLETED} from the engine's own {@code Frame.GameOverFrame}, exactly once.
 *
 * <p>Nothing here re-implements a win condition — that is the relay principle (architecture.md §1),
 * and it is why these tests observe {@code GameStatus.Phase.GAME_OVER} rather than checking conquest
 * points or unit counts themselves.
 *
 * <p><b>Skips without Docker.</b>
 */
class CompletionDetectionTest extends PostgresTestBase {

    /**
     * How many full rounds to drive looking for a terminal state. A conquest-point Normal Victory
     * (RuleId.WIN_BG_020) fires within a handful of rounds for most seeds; the bound is generous so
     * an engine change that slows victory down produces a clear failure message rather than a hang.
     */
    private static final int MAX_ROUNDS = 60;

    private final Catalog catalog = CatalogFixtures.m1Stub();
    private final Engine engine = new EngineImpl(catalog);

    @BeforeEach
    void isolate() {
        truncateSharedTables();
    }

    @Test
    void drivingToGameOverStampsCompletedAndEndedAt() {
        Fixture fixture = provision(4242L);
        GameHost host = new GameHost(catalog, engine, fixture.initial(), fixture.journal());
        new CompletionRecorder(new GameRegistry(sharedDatabase()), fixture.gameId()).installOn(host);
        try {
            assertEquals("ACTIVE", status(fixture.gameId()), "a live game must start ACTIVE");
            assertNull(endedAt(fixture.gameId()), "and with no ended_at");

            driveToGameOver(host, fixture.seats());

            assertEquals("COMPLETED", status(fixture.gameId()),
                    "reaching Frame.GameOverFrame must stamp the game COMPLETED");
            assertNotNull(endedAt(fixture.gameId()), "and stamp ended_at");
        } finally {
            host.close();
        }
    }

    /**
     * The idempotency that actually matters: a replacement container folds an already-finished game
     * back into a terminal state and must not relabel when it ended. The in-process flag cannot help
     * here — it starts out false in a fresh process — so this is really a test of {@code
     * GameRegistry.complete}'s {@code WHERE status <> 'COMPLETED'}.
     */
    @Test
    void aContainerResumedOntoAnAlreadyTerminalStateDoesNotDoubleWrite() {
        Fixture fixture = provision(4242L);
        GameState terminal;
        GameHost first = new GameHost(catalog, engine, fixture.initial(), fixture.journal());
        new CompletionRecorder(new GameRegistry(sharedDatabase()), fixture.gameId()).installOn(first);
        try {
            driveToGameOver(first, fixture.seats());
            terminal = first.currentState();
        } finally {
            first.close();
        }
        String originalEndedAt = endedAt(fixture.gameId());
        assertNotNull(originalEndedAt);

        // "A new container starts and folds into the same terminal state." A fresh recorder, a
        // fresh in-process flag — everything that could double-write, does get the chance to.
        GameHost resumed = new GameHost(catalog, engine, terminal, fixture.journal());
        CompletionRecorder recorder =
                new CompletionRecorder(new GameRegistry(sharedDatabase()), fixture.gameId());
        try {
            recorder.installOn(resumed);

            assertTrue(recorder.hasRecorded(),
                    "installing onto an already-terminal state must observe it immediately — a game "
                            + "that is already over may never commit again, so waiting for a commit "
                            + "would leave a finished game marked ACTIVE forever");
            assertEquals("COMPLETED", status(fixture.gameId()));
            assertEquals(originalEndedAt, endedAt(fixture.gameId()),
                    "ended_at must still record when the game ACTUALLY ended, not the restart time");
        } finally {
            resumed.close();
        }
    }

    /** Repeated terminal observations within one process collapse to a single write. */
    @Test
    void repeatedTerminalObservationsRecordOnlyOnce() {
        Fixture fixture = provision(4242L);
        CompletionRecorder recorder =
                new CompletionRecorder(new GameRegistry(sharedDatabase()), fixture.gameId());
        GameStatus over = new GameStatus(7, GameStatus.Phase.GAME_OVER, java.util.Optional.empty());

        recorder.recordIfTerminal(over);
        String endedAt = endedAt(fixture.gameId());
        for (int i = 0; i < 5; i++) {
            recorder.recordIfTerminal(over);
        }

        assertEquals("COMPLETED", status(fixture.gameId()));
        assertEquals(endedAt, endedAt(fixture.gameId()));
    }

    /** A non-terminal observation must never stamp anything. */
    @Test
    void aNonTerminalStatusRecordsNothing() {
        Fixture fixture = provision(4242L);
        CompletionRecorder recorder =
                new CompletionRecorder(new GameRegistry(sharedDatabase()), fixture.gameId());

        for (GameStatus.Phase phase : GameStatus.Phase.values()) {
            if (phase == GameStatus.Phase.GAME_OVER) {
                continue;
            }
            recorder.recordIfTerminal(new GameStatus(1, phase, java.util.Optional.empty()));
        }

        assertTrue(!recorder.hasRecorded());
        assertEquals("ACTIVE", status(fixture.gameId()));
        assertNull(endedAt(fixture.gameId()));
    }

    // -- helpers --

    private void driveToGameOver(GameHost host, List<PlayerId> seats) {
        for (int round = 0; round < MAX_ROUNDS; round++) {
            if (host.status().phase() == GameStatus.Phase.GAME_OVER) {
                return;
            }
            GameDriver.driveOneFullRound(host, engine, seats);
        }
        throw new AssertionError("did not reach Frame.GameOverFrame within " + MAX_ROUNDS
                + " rounds — if the engine's victory conditions have changed such that this seed no "
                + "longer terminates, pick a seed that does or raise the bound; do not weaken the "
                + "assertion, since reaching a real GameOverFrame is the entire point of this test");
    }

    private static String status(UUID gameId) {
        return SqlProbe.queryString("SELECT status FROM game WHERE id = ?", gameId);
    }

    private static String endedAt(UUID gameId) {
        return SqlProbe.queryString("SELECT ended_at::text FROM game WHERE id = ?", gameId);
    }

    record Fixture(UUID gameId, GameState initial, List<PlayerId> seats, PostgresJournal journal) {
    }

    private Fixture provision(long seedValue) {
        List<PlayerId> seats = List.of(Bootstrap.PLAYER_ONE, Bootstrap.PLAYER_TWO);
        Journal.Seed seed = new Journal.Seed(
                TreePVector.from(seats), new Ruleset(false, HashTreePSet.empty()), seedValue);
        GameRegistry registry = new GameRegistry(sharedDatabase());
        UUID gameId = registry.create(seed, CatalogExporter.CATALOG_SCHEMA_VERSION, BuildInfo.load());
        GameRegistry.Lease lease = registry.acquire(gameId).orElseThrow();
        PostgresJournal journal = PostgresJournal.create(sharedDatabase(), gameId, lease.seed(), lease.epoch());
        return new Fixture(gameId, GameState.newGame(seed.players(), seed.ruleset(), seed.seed()),
                seats, journal);
    }
}
