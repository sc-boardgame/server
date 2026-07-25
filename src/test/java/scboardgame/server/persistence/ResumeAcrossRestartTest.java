package scboardgame.server.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import engine.Engine;
import engine.EngineImpl;
import engine.catalog.CatalogFixtures;
import engine.command.Command;
import engine.state.GameState;
import engine.state.PlayerId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import scboardgame.server.ServerMain;
import scboardgame.server.host.GameDriver;
import scboardgame.server.host.GameHost;

/**
 * The end-to-end promise of P2, through {@code ServerMain} itself (persistence/plan.md P2 "Tests to
 * write" → {@code ResumeAcrossRestartTest}): kill a container mid-game, point a replacement at the
 * same {@code SCBG_GAME_ID}, and it rebuilds an identical {@code GameState}, resumes {@code seq}
 * correctly, and holds a lease exactly one epoch higher.
 *
 * <p>Deliberately goes through {@code ServerMain.start} rather than assembling the pieces by hand:
 * the startup <em>wiring</em> is as much a part of this claim as {@code PostgresJournal} is, and
 * every other test in this package bypasses it.
 *
 * <p><b>Skips without Docker.</b>
 */
class ResumeAcrossRestartTest extends PostgresTestBase {

    private final Engine engine = new EngineImpl(CatalogFixtures.m1Stub());

    @BeforeEach
    void isolate() {
        truncateSharedTables();
    }

    @Test
    void aReplacementContainerRebuildsTheIdenticalStateAndResumesTheSeqCounter() {
        // Phase 1: provision standalone (no SCBG_GAME_ID) and play.
        GameState preRestartState;
        long preRestartWatermark;
        UUID gameId;
        int firstEpoch;
        String firstSeatToken;

        ServerMain.Running first = ServerMain.start(0, 4242L, 4096, config(null));
        try {
            gameId = UUID.fromString(first.gameId());
            firstEpoch = SqlProbe.queryInt("SELECT epoch FROM game WHERE id = ?", gameId);
            assertEquals(1, firstEpoch, "a freshly provisioned-and-acquired game holds epoch 1");
            assertEquals("ACTIVE", SqlProbe.queryString("SELECT status FROM game WHERE id = ?", gameId));
            firstSeatToken = first.seats().tokensByPlayer().values().iterator().next();

            GameDriver.driveOneFullRound(first.host(), engine, first.players());
            preRestartState = first.host().currentState();
            preRestartWatermark = first.host().watermark();
            assertTrue(preRestartWatermark > 0);
            assertEquals(preRestartWatermark,
                    SqlProbe.queryLong("SELECT last_seq FROM game WHERE id = ?", gameId));
        } finally {
            first.stop();
        }

        // Phase 2: "the container was killed" — a replacement with the SAME game id.
        ServerMain.Running second = ServerMain.start(0, 999L, 4096, config(gameId.toString()));
        try {
            assertEquals(gameId.toString(), second.gameId(),
                    "the replacement must serve the game it was pointed at, not provision a new one");
            assertEquals(firstEpoch + 1, SqlProbe.queryInt("SELECT epoch FROM game WHERE id = ?", gameId),
                    "the replacement's acquire must bump the epoch by exactly 1, fencing out the old one");

            assertEquals(preRestartState, second.host().currentState(),
                    "the replacement must rebuild an IDENTICAL GameState by folding the command log "
                            + "alone — note it was even started with a different startup seed (999L), "
                            + "which is ignored entirely on the resume path");
            assertEquals(preRestartWatermark, second.host().watermark(),
                    "and resume the watermark exactly where the previous container left off");

            PlayerId actor = null;
            Command chosen = null;
            for (PlayerId seat : second.players()) {
                List<Command> offered = second.host().legalCommands(seat);
                if (!offered.isEmpty()) {
                    actor = seat;
                    chosen = GameDriver.pick(offered);
                    break;
                }
            }
            assertTrue(actor != null, "the resumed game must still offer a legal command");
            GameHost.Accepted accepted =
                    assertInstanceOf(GameHost.Accepted.class, second.host().submit(actor, chosen));
            assertEquals(preRestartWatermark + 1, accepted.firstSeq(),
                    "the first command after restart must continue the seq run with no gap or collision");
            assertEquals(firstEpoch + 1, SqlProbe.queryInt(
                            "SELECT epoch FROM game_entry WHERE game_id = ? AND first_seq = ?",
                            gameId, accepted.firstSeq()),
                    "and the new entry must be stamped with the replacement's own epoch");

            // Documented consequence of InMemorySeats.mint (P2 task 9): seat tokens are minted fresh
            // per container, so they DO change across a restart. Asserted rather than merely
            // documented, so a future change to stable signed tokens shows up here as a deliberate
            // decision rather than a silent one.
            String secondSeatToken = second.seats().tokensByPlayer().values().iterator().next();
            assertNotEquals(firstSeatToken, secondSeatToken,
                    "seat tokens are minted per container and therefore change across a restart — "
                            + "see ServerMain's javadoc; a manager wanting stable tokens must supply "
                            + "its own Seats implementation (ch. 7)");
        } finally {
            second.stop();
        }
    }

    /** A third container resumes just as cleanly: the epoch keeps climbing, the state keeps matching. */
    @Test
    void repeatedRestartsKeepIncrementingTheEpochByExactlyOne() {
        UUID gameId;
        ServerMain.Running first = ServerMain.start(0, 4242L, 4096, config(null));
        try {
            gameId = UUID.fromString(first.gameId());
            GameDriver.driveOneFullRound(first.host(), engine, first.players());
        } finally {
            first.stop();
        }

        GameState previousState = null;
        for (int restart = 2; restart <= 4; restart++) {
            ServerMain.Running running = ServerMain.start(0, 1L, 4096, config(gameId.toString()));
            try {
                assertEquals(restart, SqlProbe.queryInt("SELECT epoch FROM game WHERE id = ?", gameId),
                        "restart " + restart + " must hold exactly epoch " + restart);
                if (previousState != null) {
                    assertEquals(previousState, running.host().currentState(),
                            "every restart must fold to the same state — replay is deterministic");
                }
                previousState = running.host().currentState();
            } finally {
                running.stop();
            }
        }
    }

    /** Pointing a container at a COMPLETED game must fail startup, naming the status. */
    @Test
    void startingAgainstACompletedGameFailsStartupNamingTheStatus() {
        UUID gameId;
        ServerMain.Running first = ServerMain.start(0, 4242L, 4096, config(null));
        try {
            gameId = UUID.fromString(first.gameId());
        } finally {
            first.stop();
        }
        new GameRegistry(sharedDatabase()).complete(gameId);

        String id = gameId.toString();
        IllegalStateException failure = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalStateException.class, () -> ServerMain.start(0, 1L, 4096, config(id)),
                "a container must refuse to start against a finished game rather than append past "
                        + "its final state");
        assertTrue(failure.getMessage().contains("COMPLETED")
                        || (failure.getCause() != null && failure.getCause().getMessage().contains("COMPLETED")),
                "the failure must name the game's actual status, got: " + failure.getMessage());
    }

    /** A {@link PersistenceConfig} pointed at the shared container, optionally resuming {@code gameId}. */
    private static PersistenceConfig config(String gameId) {
        Map<String, String> env = new HashMap<>();
        env.put("SCBG_PERSISTENCE", "postgres");
        env.put("SCBG_DB_URL", container().getJdbcUrl());
        env.put("SCBG_DB_USER", container().getUsername());
        env.put("SCBG_DB_PASSWORD", container().getPassword());
        // The shared database is already migrated by PostgresTestBase; validate is what a real
        // container does by default, and exercising that default here is worth more than migrating.
        env.put("SCBG_DB_MIGRATE", "false");
        if (gameId != null) {
            env.put("SCBG_GAME_ID", gameId);
        }
        return PersistenceConfig.fromMap(env);
    }
}
