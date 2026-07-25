package scboardgame.server.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import engine.Engine;
import engine.EngineImpl;
import engine.catalog.Catalog;
import engine.catalog.CatalogExporter;
import engine.catalog.CatalogFixtures;
import engine.event.Event;
import engine.state.GameState;
import engine.state.PlayerId;
import engine.state.Ruleset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pcollections.HashTreePSet;
import org.pcollections.TreePVector;
import scboardgame.server.auth.CommandActor;
import scboardgame.server.bootstrap.Bootstrap;
import scboardgame.server.codec.OutboundJson;
import scboardgame.server.host.GameDriver;
import scboardgame.server.host.GameHost;
import scboardgame.server.host.Journal;

/**
 * The archival record's own integrity, after a real driven game (persistence/plan.md P2 "Tests to
 * write" → {@code EventPersistenceTest}). Events are <em>derived</em> data (plan.md §6 decision 1) —
 * never folded on load — which is precisely why nothing else would notice if they were wrong. These
 * assertions are the only thing standing between "the archive is a faithful record" and "the archive
 * quietly diverged from the game six months ago".
 *
 * <p><b>Skips without Docker.</b>
 */
class EventPersistenceTest extends PostgresTestBase {

    private final Catalog catalog = CatalogFixtures.m1Stub();
    private final Engine engine = new EngineImpl(catalog);

    @BeforeEach
    void isolate() {
        truncateSharedTables();
    }

    @Test
    void everyEventOfADrivenGameIsStoredExactlyOnceInAGapFreeSeqRun() {
        Driven driven = driveAGame();

        int eventRows = SqlProbe.queryInt(
                "SELECT count(*) FROM game_event WHERE game_id = ?", driven.gameId());
        int declaredEvents = SqlProbe.queryInt(
                "SELECT coalesce(sum(event_count), 0) FROM game_entry WHERE game_id = ?", driven.gameId());

        assertTrue(eventRows > 0, "the driven game must have produced events");
        assertEquals(declaredEvents, eventRows,
                "count(game_event) must equal sum(game_entry.event_count) — a mismatch means events "
                        + "were lost or duplicated relative to what the entries claim they emitted");

        long lastSeq = SqlProbe.queryLong("SELECT last_seq FROM game WHERE id = ?", driven.gameId());
        assertEquals(driven.watermark(), lastSeq,
                "game.last_seq must match the live host's watermark exactly");

        List<Long> seqs = SqlProbe.queryLongs(
                "SELECT seq FROM game_event WHERE game_id = ? ORDER BY seq", driven.gameId());
        assertEquals(lastSeq, seqs.size(),
                "there must be exactly last_seq event rows — seqs run 1..last_seq with nothing missing");
        for (int i = 0; i < seqs.size(); i++) {
            assertEquals(i + 1L, seqs.get(i),
                    "stored event seqs must be gap-free from 1 to last_seq; first break at index " + i);
        }
    }

    @Test
    void eachStoredEventEqualsOutboundJsonEncodeOfTheEventReduceEmitted() {
        Driven driven = driveAGame();

        List<String> stored = SqlProbe.queryStrings(
                "SELECT event::text FROM game_event WHERE game_id = ? ORDER BY seq", driven.gameId());

        int index = 0;
        for (Journal.Entry entry : driven.entries()) {
            for (Event event : entry.events()) {
                String expected = OutboundJson.encode(event).toString();
                assertTrue(PostgresJournal.jsonEquals(stored.get(index), expected),
                        "stored event at seq " + (index + 1) + " must equal OutboundJson.encode of the "
                                + "event reduce emitted.\n  stored:   " + stored.get(index)
                                + "\n  expected: " + expected);
                index++;
            }
        }
        assertEquals(stored.size(), index, "every stored event must have been accounted for");
    }

    @Test
    void everyEntryFirstSeqResolvesToARealEntryAndEveryEventBelongsToItsOwnEntry() {
        Driven driven = driveAGame();

        // The composite FK already guarantees the first half at the schema level; asserting it here
        // catches a future migration that drops the constraint, which nothing else would notice.
        assertEquals(0, SqlProbe.queryInt("""
                        SELECT count(*) FROM game_event ev
                        WHERE ev.game_id = ?
                          AND NOT EXISTS (SELECT 1 FROM game_entry en
                                          WHERE en.game_id = ev.game_id AND en.first_seq = ev.entry_first_seq)
                        """, driven.gameId()),
                "every game_event.entry_first_seq must resolve to a real game_entry");

        // The stronger, non-schema-enforceable half: each event's seq must fall inside the seq run
        // its own entry claims. An event filed under the right entry but at the wrong seq would
        // satisfy the FK and still be wrong.
        assertEquals(0, SqlProbe.queryInt("""
                        SELECT count(*) FROM game_event ev
                        JOIN game_entry en ON en.game_id = ev.game_id AND en.first_seq = ev.entry_first_seq
                        WHERE ev.game_id = ?
                          AND (ev.seq < en.first_seq OR ev.seq > en.first_seq + en.event_count - 1)
                        """, driven.gameId()),
                "every event's seq must lie inside [first_seq, first_seq + event_count) of its own entry");
    }

    @Test
    void everyEntryRecordsTheActorWhoSubmittedTheCommandAndTheWritersEpoch() {
        Driven driven = driveAGame();

        List<String> actors = SqlProbe.queryStrings(
                "SELECT actor FROM game_entry WHERE game_id = ? ORDER BY first_seq", driven.gameId());
        assertEquals(driven.entries().size(), actors.size());
        for (int i = 0; i < actors.size(); i++) {
            assertEquals(CommandActor.actorOf(driven.entries().get(i).command()).leader(), actors.get(i),
                    "game_entry.actor must be CommandActor.actorOf(command).leader() for entry " + i);
        }

        assertEquals(0, SqlProbe.queryInt(
                        "SELECT count(*) FROM game_entry WHERE game_id = ? AND epoch <> ?",
                        driven.gameId(), driven.epoch()),
                "every entry must carry the epoch of the container that wrote it");
    }

    // -- fixture --

    record Driven(UUID gameId, int epoch, List<Journal.Entry> entries, long watermark) {
    }

    private Driven driveAGame() {
        List<PlayerId> seats = List.of(Bootstrap.PLAYER_ONE, Bootstrap.PLAYER_TWO);
        Journal.Seed seed = new Journal.Seed(
                TreePVector.from(seats), new Ruleset(false, HashTreePSet.empty()), 4242L);
        GameRegistry registry = new GameRegistry(sharedDatabase());
        UUID gameId = registry.create(seed, CatalogExporter.CATALOG_SCHEMA_VERSION, BuildInfo.load());
        GameRegistry.Lease lease = registry.acquire(gameId).orElseThrow();
        PostgresJournal journal = PostgresJournal.create(sharedDatabase(), gameId, lease.seed(), lease.epoch());

        GameState initial = GameState.newGame(seed.players(), seed.ruleset(), seed.seed());
        GameHost host = new GameHost(catalog, engine, initial, journal);
        try {
            GameDriver.driveOneFullRound(host, engine, seats);
            return new Driven(gameId, lease.epoch(), host.journal().entriesFrom(0), host.watermark());
        } finally {
            host.close();
        }
    }
}
