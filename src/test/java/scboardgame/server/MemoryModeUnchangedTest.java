package scboardgame.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import engine.EngineImpl;
import engine.catalog.CatalogFixtures;
import engine.command.Command;
import engine.state.PlayerId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import scboardgame.server.host.GameDriver;
import scboardgame.server.host.GameHost;
import scboardgame.server.host.InMemoryJournal;
import scboardgame.server.host.Journal;
import scboardgame.server.persistence.PersistenceConfig;

/**
 * P2's most boring exit criterion, and the one most worth asserting: with {@code SCBG_PERSISTENCE}
 * unset, {@code ServerMain.start} behaves <b>exactly</b> as it did before persistence existed
 * (persistence/plan.md §6 decision 5, P2 task 9). The phase doc is explicit that this must be
 * "asserted with a test rather than by inspection" — inspection is how a default quietly stops being
 * one.
 *
 * <p>Every pre-existing test in this suite runs through this path, so a regression here would break
 * far more than this file. That is exactly why it is worth having one test whose <em>purpose</em> is
 * this, rather than relying on the others to notice incidentally.
 *
 * <p><b>Uses no database and must never skip.</b>
 */
class MemoryModeUnchangedTest {

    @Test
    void anEmptyEnvironmentYieldsMemoryMode() {
        assertEquals(PersistenceConfig.Mode.MEMORY, PersistenceConfig.fromMap(Map.of()).mode(),
                "MEMORY is the default when SCBG_PERSISTENCE is unset — the existing suite and the "
                        + "local dev loop must never need a database");
    }

    @Test
    void startInMemoryOpensNoDatabaseAndUsesAnInMemoryJournal() {
        ServerMain.Running running = ServerMain.start(0, 4242L, 4096, PersistenceConfig.fromMap(Map.of()));
        try {
            assertNull(running.database(),
                    "MEMORY mode must never open a connection pool — a non-null Database here means "
                            + "the default path now depends on persistence infrastructure");
            assertInstanceOf(InMemoryJournal.class, running.host().journal(),
                    "MEMORY mode must keep using InMemoryJournal, untouched by P2");
            assertTrue(running.port() > 0, "the server must actually be listening");
            assertEquals(2, running.players().size());
            assertEquals(2, running.seats().tokensByPlayer().size());
        } finally {
            running.stop();
        }
    }

    /**
     * The sharp version of "touches no persistence class": database <em>credentials are present in
     * the environment</em> and deliberately point at a host that cannot exist. If the MEMORY path
     * consulted them at all, this would hang on connect or fail startup. It returns a working server
     * instead, which is only possible if the persistence branch was never entered.
     */
    @Test
    void memoryModeIgnoresDatabaseSettingsEntirelyEvenWhenTheyArePresentAndBroken() {
        Map<String, String> env = new HashMap<>();
        // SCBG_PERSISTENCE deliberately absent -> MEMORY.
        env.put("SCBG_DB_URL", "jdbc:postgresql://this-host-does-not-exist.invalid:5432/nope");
        env.put("SCBG_DB_USER", "nobody");
        env.put("SCBG_DB_PASSWORD", "wrong");
        env.put("SCBG_GAME_ID", "00000000-0000-0000-0000-000000000000");
        PersistenceConfig config = PersistenceConfig.fromMap(env);
        assertEquals(PersistenceConfig.Mode.MEMORY, config.mode());

        ServerMain.Running running = ServerMain.start(0, 4242L, 4096, config);
        try {
            assertNull(running.database());
            assertInstanceOf(InMemoryJournal.class, running.host().journal());
            // Even SCBG_GAME_ID is ignored: MEMORY mode mints its own id, as it always has.
            assertTrue(!running.gameId().equals("00000000-0000-0000-0000-000000000000"),
                    "MEMORY mode must not adopt SCBG_GAME_ID — that variable belongs to the "
                            + "POSTGRES resume path alone");
        } finally {
            running.stop();
        }
    }

    /** The pipeline itself is unchanged: commands commit, seqs run from 1, the journal folds back. */
    @Test
    void theCommandPipelineBehavesExactlyAsBefore() {
        ServerMain.Running running = ServerMain.start(0, 4242L, 4096, PersistenceConfig.fromMap(Map.of()));
        try {
            GameHost host = running.host();
            List<PlayerId> seats = running.players();

            PlayerId actor = null;
            Command chosen = null;
            for (PlayerId seat : seats) {
                List<Command> offered = host.legalCommands(seat);
                if (!offered.isEmpty()) {
                    actor = seat;
                    chosen = GameDriver.pick(offered);
                    break;
                }
            }
            GameHost.Accepted first = assertInstanceOf(GameHost.Accepted.class, host.submit(actor, chosen));
            assertEquals(1, first.firstSeq(), "a brand-new in-memory game still starts at seq 1");

            GameDriver.driveOneFullRound(host, new EngineImpl(CatalogFixtures.m1Stub()), seats);

            long expected = 1;
            for (Journal.Entry entry : host.journal().entriesFrom(0)) {
                assertEquals(expected, entry.firstSeq(), "seqs must still be one gap-free run");
                expected += entry.events().size();
            }
            assertEquals(expected - 1, host.watermark());
        } finally {
            running.stop();
        }
    }

    /** {@code stop()} on a MEMORY-mode server must not trip over the null {@code Database}. */
    @Test
    void stoppingAMemoryModeServerIsClean() {
        ServerMain.Running running = ServerMain.start(0, 4242L, 4096, PersistenceConfig.fromMap(Map.of()));
        running.stop();
        running.stop(); // idempotent enough not to blow up on a double stop
    }
}
