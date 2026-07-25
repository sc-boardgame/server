package scboardgame.server.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import engine.Engine;
import engine.EngineImpl;
import engine.catalog.Catalog;
import engine.catalog.CatalogExporter;
import engine.catalog.CatalogFixtures;
import engine.state.GameState;
import engine.state.PlayerId;
import engine.state.Ruleset;
import java.util.ArrayList;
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
import scboardgame.server.host.Subscriber;

/**
 * The archive and the live feed must agree on {@code seq}, one for one (persistence/plan.md P2
 * "Tests to write" → {@code EventSeqAlignmentTest}).
 *
 * <p>This is the assertion that catches an off-by-one nobody else would. {@code GameHost.fanOut}
 * assigns {@code firstSeq + i} to the events it delivers to subscribers; {@code
 * PostgresJournal.insertEvents} assigns {@code firstSeq + i} to the rows it stores. Those are two
 * independent pieces of code computing the same thing. If they ever disagree, every individual
 * component still looks correct — the feed is gap-free, the archive is gap-free, the fold still
 * reproduces the state — and yet a client's {@code Last-Event-ID} resume point would no longer mean
 * the same thing as the archive's {@code seq}, silently and permanently.
 *
 * <p><b>Skips without Docker.</b>
 */
class EventSeqAlignmentTest extends PostgresTestBase {

    private final Catalog catalog = CatalogFixtures.m1Stub();
    private final Engine engine = new EngineImpl(catalog);

    @BeforeEach
    void isolate() {
        truncateSharedTables();
    }

    @Test
    void storedEventSeqsMatchOneForOneWhatFanOutDeliveredToASubscriber() {
        List<PlayerId> seats = List.of(Bootstrap.PLAYER_ONE, Bootstrap.PLAYER_TWO);
        Journal.Seed seed = new Journal.Seed(
                TreePVector.from(seats), new Ruleset(false, HashTreePSet.empty()), 4242L);
        GameRegistry registry = new GameRegistry(sharedDatabase());
        UUID gameId = registry.create(seed, CatalogExporter.CATALOG_SCHEMA_VERSION, BuildInfo.load());
        GameRegistry.Lease lease = registry.acquire(gameId).orElseThrow();
        PostgresJournal journal = PostgresJournal.create(sharedDatabase(), gameId, lease.seed(), lease.epoch());

        GameState initial = GameState.newGame(seed.players(), seed.ruleset(), seed.seed());
        GameHost host = new GameHost(catalog, engine, initial, journal);
        // Subscribed BEFORE the first command, so the subscriber sees the complete run from seq 1.
        Subscriber subscriber = new Subscriber(Bootstrap.PLAYER_ONE, 100_000);
        host.subscribe(subscriber);

        List<Long> deliveredSeqs = new ArrayList<>();
        try {
            GameDriver.driveOneFullRound(host, engine, seats);
            for (Subscriber.Delivery delivery : subscriber.drain()) {
                deliveredSeqs.add(delivery.seq());
            }
        } finally {
            host.unsubscribe(subscriber);
            host.close();
        }

        assertTrue(!subscriber.overflowed(),
                "the subscriber queue must not have overflowed, or the comparison would be against "
                        + "a truncated live feed rather than the whole one");
        assertTrue(!deliveredSeqs.isEmpty(), "the drive must have delivered events");

        List<Long> storedSeqs = SqlProbe.queryLongs(
                "SELECT seq FROM game_event WHERE game_id = ? ORDER BY seq", gameId);

        assertEquals(deliveredSeqs, storedSeqs,
                "the seqs stored in game_event must be exactly, in order, the seqs GameHost.fanOut "
                        + "delivered over the same commands — if these ever diverge, a client's "
                        + "Last-Event-ID no longer means what the archive's seq means");
        assertEquals(host.watermark(), storedSeqs.get(storedSeqs.size() - 1).longValue(),
                "and the highest stored seq must be the watermark the host published");
    }
}
