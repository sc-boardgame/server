package scboardgame.server.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import engine.Engine;
import engine.EngineImpl;
import engine.catalog.Catalog;
import engine.catalog.CatalogExporter;
import engine.catalog.CatalogFixtures;
import engine.command.Command;
import engine.state.GameState;
import engine.state.PlayerId;
import engine.state.Ruleset;
import engine.state.Variant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pcollections.HashTreePSet;
import org.pcollections.TreePVector;
import scboardgame.server.bootstrap.Bootstrap;
import scboardgame.server.host.GameDriver;
import scboardgame.server.host.GameHost;
import scboardgame.server.host.Journal;

/**
 * {@code DurableJournalTest}'s suite, case for case, against the PostgreSQL backend
 * (persistence/plan.md P2 "Tests to write" → "Ported from DurableJournalTest"). Same properties, new
 * storage: fold the persisted command log alone and you must get the live {@code GameState} back,
 * with the seq counter resuming with neither a collision nor a gap.
 *
 * <p><b>Skips without Docker</b> via {@link PostgresTestBase}'s gate.
 */
class PostgresJournalTest extends PostgresTestBase {

    private final Catalog catalog = CatalogFixtures.m1Stub();
    private final Engine engine = new EngineImpl(catalog);

    @BeforeEach
    void isolate() {
        truncateSharedTables();
    }

    @Test
    void foldingThePersistedCommandLogReproducesTheLiveCurrentStateExactly() {
        Fixture fixture = provision(555L, new Ruleset(false, HashTreePSet.empty()));
        GameHost host = new GameHost(catalog, engine, fixture.initial(), fixture.journal());
        try {
            GameDriver.driveOneFullRound(host, engine, fixture.seats());

            // A brand-new load, sharing no in-memory object with the journal that wrote the rows.
            PostgresJournal.Loaded loaded =
                    PostgresJournal.load(sharedDatabase(), fixture.gameId(), engine, fixture.epoch());

            assertEquals(host.currentState(), loaded.current(),
                    "folding the persisted game_entry rows from newGame + reduce must reproduce the "
                            + "live current state exactly");
            assertEquals(host.watermark() + 1, loaded.nextSeq(),
                    "the fold's resume seq must be exactly one past the live watermark");
            assertTrue(loaded.journal().size() > 0, "at least one command must have been recorded");
            assertEquals(host.journal().size(), loaded.journal().size());
        } finally {
            host.close();
        }
    }

    @Test
    void restartingFromThePersistedJournalRebuildsIdenticalStateAndResumesTheSeqCounter() {
        // Seed 4242L is the one S1/S3 already pinned: it completes a clean full round with no early
        // Normal Victory, so both seats still have a legal command available once the "restarted"
        // host is up — this test needs a live game to submit into, not a legitimately-reached
        // GameOverFrame where every command is refused by design.
        Fixture fixture = provision(4242L, new Ruleset(false, HashTreePSet.empty()));

        GameState preRestartState;
        long preRestartWatermark;
        GameHost before = new GameHost(catalog, engine, fixture.initial(), fixture.journal());
        try {
            GameDriver.driveOneFullRound(before, engine, fixture.seats());
            preRestartState = before.currentState();
            preRestartWatermark = before.watermark();
        } finally {
            before.close();
        }

        // "The container died." A replacement acquires the same game — note the epoch bump is a
        // real one, exactly as a restarted container would do.
        GameRegistry registry = new GameRegistry(sharedDatabase());
        GameRegistry.Lease lease = registry.acquire(fixture.gameId()).orElseThrow();
        assertEquals(fixture.epoch() + 1, lease.epoch(),
                "a restart must bump the epoch by exactly one, fencing out the previous container");

        PostgresJournal.Loaded loaded =
                PostgresJournal.load(sharedDatabase(), fixture.gameId(), engine, lease.epoch());
        GameHost after = new GameHost(catalog, engine, loaded.current(), loaded.journal());
        try {
            assertEquals(preRestartState, after.currentState(),
                    "a restarted GameHost must rebuild exactly the pre-restart current state");
            assertEquals(preRestartWatermark, after.watermark(),
                    "a restarted GameHost's watermark must resume exactly where the previous one left off");
            assertEquals(preRestartWatermark + 1, loaded.nextSeq());

            PlayerId actor = null;
            Command chosen = null;
            for (PlayerId seat : fixture.seats()) {
                List<Command> offered = after.legalCommands(seat);
                if (!offered.isEmpty()) {
                    actor = seat;
                    chosen = GameDriver.pick(offered);
                    break;
                }
            }
            assertTrue(actor != null, "the restarted host must offer at least one legal command");

            GameHost.Accepted accepted = assertInstanceOf(GameHost.Accepted.class, after.submit(actor, chosen));
            assertEquals(preRestartWatermark + 1, accepted.firstSeq(),
                    "the first command after restart must resume the seq counter with no gap or collision");

            List<Journal.Entry> all = after.journal().entriesFrom(0);
            Journal.Entry lastBefore = all.get(all.size() - 2);
            Journal.Entry firstAfter = all.get(all.size() - 1);
            assertEquals(preRestartWatermark, lastBefore.firstSeq() + lastBefore.events().size() - 1);
            assertEquals(preRestartWatermark + 1, firstAfter.firstSeq());
        } finally {
            after.close();
        }
    }

    /**
     * Seed fidelity: the {@code game} row must round-trip {@code players} <b>in order</b>, the
     * ruleset including a non-empty {@code PSet<Variant>}, and the seed. Order matters because
     * {@code GameState.newGame} derives turn order from it — a set-like round trip that reordered
     * the seats would rebuild a different game while looking superficially correct.
     */
    @Test
    void theGameRowRoundTripsPlayersInOrderTheRulesetAndTheSeed() {
        Ruleset ruleset = new Ruleset(true, HashTreePSet.from(List.of(Variant.values()[0])));
        assertTrue(!ruleset.variants().isEmpty(), "this test must exercise a non-empty variant set");
        Fixture fixture = provision(987654321L, ruleset);

        PostgresJournal.Loaded loaded =
                PostgresJournal.load(sharedDatabase(), fixture.gameId(), engine, fixture.epoch());
        Journal.Seed roundTripped = loaded.journal().seed();

        assertEquals(List.copyOf(fixture.seed().players()), List.copyOf(roundTripped.players()),
                "players must round-trip in seat order");
        assertEquals(ruleset.broodWar(), roundTripped.ruleset().broodWar());
        assertEquals(ruleset.variants(), roundTripped.ruleset().variants(),
                "a non-empty PSet<Variant> must round-trip through RulesetCodec intact");
        assertEquals(987654321L, roundTripped.seed());
        assertEquals(GameState.newGame(fixture.seed().players(), ruleset, 987654321L), loaded.current(),
                "an untouched game must fold back to exactly newGame(seed)");
    }

    /**
     * No double-append (S6 Hazard A, on the new backend): loading a populated journal and committing
     * one more command must leave exactly {@code n + 1} entry rows — the fold must not re-write what
     * it just read.
     */
    @Test
    void loadingAPopulatedJournalAndCommittingOneCommandLeavesExactlyOneMoreEntry() {
        Fixture fixture = provision(4242L, new Ruleset(false, HashTreePSet.empty()));
        int entriesBefore;
        GameHost before = new GameHost(catalog, engine, fixture.initial(), fixture.journal());
        try {
            GameDriver.driveOneFullRound(before, engine, fixture.seats());
            entriesBefore = countRows("game_entry", fixture.gameId());
        } finally {
            before.close();
        }
        assertTrue(entriesBefore > 0);

        GameRegistry registry = new GameRegistry(sharedDatabase());
        int epoch = registry.acquire(fixture.gameId()).orElseThrow().epoch();
        PostgresJournal.Loaded loaded =
                PostgresJournal.load(sharedDatabase(), fixture.gameId(), engine, epoch);

        assertEquals(entriesBefore, countRows("game_entry", fixture.gameId()),
                "merely LOADING must not write a single row — the fold replays through engine.reduce, "
                        + "never through GameHost.submit (S6 Hazard A)");

        GameHost after = new GameHost(catalog, engine, loaded.current(), loaded.journal());
        try {
            PlayerId actor = null;
            Command chosen = null;
            for (PlayerId seat : fixture.seats()) {
                List<Command> offered = after.legalCommands(seat);
                if (!offered.isEmpty()) {
                    actor = seat;
                    chosen = GameDriver.pick(offered);
                    break;
                }
            }
            assertInstanceOf(GameHost.Accepted.class, after.submit(actor, chosen));

            assertEquals(entriesBefore + 1, countRows("game_entry", fixture.gameId()),
                    "exactly one new entry row — no double-append of the replayed history");
        } finally {
            after.close();
        }
    }

    // -- fixture --

    /** A provisioned, acquired, empty game ready to be driven. */
    record Fixture(UUID gameId, int epoch, Journal.Seed seed, GameState initial,
                   List<PlayerId> seats, PostgresJournal journal) {
    }

    private Fixture provision(long seedValue, Ruleset ruleset) {
        List<PlayerId> seats = List.of(Bootstrap.PLAYER_ONE, Bootstrap.PLAYER_TWO);
        Journal.Seed seed = new Journal.Seed(TreePVector.from(seats), ruleset, seedValue);
        GameRegistry registry = new GameRegistry(sharedDatabase());
        UUID gameId = registry.create(seed, CatalogExporter.CATALOG_SCHEMA_VERSION, BuildInfo.load());
        GameRegistry.Lease lease = registry.acquire(gameId).orElseThrow();
        assertEquals(1, lease.epoch(), "the first acquire of a PROVISIONING game must yield epoch 1");
        PostgresJournal journal = PostgresJournal.create(sharedDatabase(), gameId, lease.seed(), lease.epoch());
        GameState initial = GameState.newGame(seed.players(), seed.ruleset(), seed.seed());
        return new Fixture(gameId, lease.epoch(), seed, initial, seats, journal);
    }

    /** Test-only convenience so the assertions above read as row counts, not as SQL. */
    static int countRows(String table, UUID gameId) {
        return SqlProbe.queryInt("SELECT count(*) FROM " + table + " WHERE game_id = ?", gameId);
    }
}
