package scboardgame.server.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import engine.catalog.CatalogExporter;
import engine.state.PlayerId;
import engine.state.Ruleset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pcollections.HashTreePSet;
import org.pcollections.TreePVector;
import scboardgame.server.bootstrap.Bootstrap;
import scboardgame.server.host.Journal;

/**
 * The fencing lease's own state machine (persistence/plan.md P2 task 5): {@code PROVISIONING} →
 * {@code ACTIVE} on first acquire, epoch monotonically increasing per acquire, and — the load-bearing
 * one — <b>no lease at all</b> for a {@code COMPLETED}/{@code ABANDONED} or unknown game, because a
 * container must never append past a finished game's final state.
 *
 * <p><b>Skips without Docker.</b>
 */
class GameRegistryLeaseTest extends PostgresTestBase {

    private GameRegistry registry;

    @BeforeEach
    void isolate() {
        truncateSharedTables();
        registry = new GameRegistry(sharedDatabase());
    }

    @Test
    void createWritesAProvisioningRowStampedWithTheBuildVersions() {
        BuildInfo versions = BuildInfo.load();
        UUID gameId = registry.create(seed(), CatalogExporter.CATALOG_SCHEMA_VERSION, versions);

        assertEquals("PROVISIONING", SqlProbe.queryString("SELECT status FROM game WHERE id = ?", gameId));
        assertEquals(0, SqlProbe.queryInt("SELECT epoch FROM game WHERE id = ?", gameId),
                "a freshly created game has not been acquired by anything yet");
        assertEquals(0, SqlProbe.queryLong("SELECT last_seq FROM game WHERE id = ?", gameId));
        assertEquals(versions.engineVersion(),
                SqlProbe.queryString("SELECT engine_version FROM game WHERE id = ?", gameId));
        assertEquals(versions.serverVersion(),
                SqlProbe.queryString("SELECT server_version FROM game WHERE id = ?", gameId));
        assertEquals(CatalogExporter.CATALOG_SCHEMA_VERSION,
                SqlProbe.queryInt("SELECT catalog_schema_version FROM game WHERE id = ?", gameId));
        assertEquals(Optional.of("PROVISIONING"), registry.statusOf(gameId));
    }

    @Test
    void acquireOnProvisioningReturnsEpochOneAndFlipsToActive() {
        UUID gameId = registry.create(seed(), CatalogExporter.CATALOG_SCHEMA_VERSION, BuildInfo.load());

        GameRegistry.Lease lease = registry.acquire(gameId).orElseThrow();

        assertEquals(1, lease.epoch(), "the first acquire must yield epoch 1");
        assertEquals(gameId, lease.gameId());
        assertEquals("ACTIVE", SqlProbe.queryString("SELECT status FROM game WHERE id = ?", gameId));
        assertTrue(SqlProbe.queryString("SELECT started_at::text FROM game WHERE id = ?", gameId) != null,
                "the first acquire must stamp started_at");
        assertEquals(List.copyOf(seed().players()), List.copyOf(lease.seed().players()),
                "the lease must carry the seed record the fold needs, in seat order");
        assertEquals(seed().seed(), lease.seed().seed());
    }

    @Test
    void aSecondAcquireReturnsEpochTwoAndKeepsTheOriginalStartedAt() {
        UUID gameId = registry.create(seed(), CatalogExporter.CATALOG_SCHEMA_VERSION, BuildInfo.load());
        registry.acquire(gameId).orElseThrow();
        String firstStartedAt = SqlProbe.queryString("SELECT started_at::text FROM game WHERE id = ?", gameId);

        GameRegistry.Lease second = registry.acquire(gameId).orElseThrow();

        assertEquals(2, second.epoch(), "each restart must bump the epoch by exactly one");
        assertEquals("ACTIVE", SqlProbe.queryString("SELECT status FROM game WHERE id = ?", gameId));
        assertEquals(firstStartedAt,
                SqlProbe.queryString("SELECT started_at::text FROM game WHERE id = ?", gameId),
                "started_at is COALESCEd, so it records the FIRST start — not the latest restart");
    }

    @Test
    void acquireOnACompletedGameReturnsEmpty() {
        UUID gameId = registry.create(seed(), CatalogExporter.CATALOG_SCHEMA_VERSION, BuildInfo.load());
        registry.acquire(gameId).orElseThrow();
        registry.complete(gameId);

        assertEquals(Optional.empty(), registry.acquire(gameId),
                "a COMPLETED game must yield no lease — a container must never append past a "
                        + "finished game's final state");
        assertEquals(Optional.of("COMPLETED"), registry.statusOf(gameId),
                "and the refused acquire must not have disturbed the status");
        assertEquals(1, SqlProbe.queryInt("SELECT epoch FROM game WHERE id = ?", gameId),
                "nor bumped the epoch");
    }

    @Test
    void acquireOnAnAbandonedGameReturnsEmpty() {
        UUID gameId = registry.create(seed(), CatalogExporter.CATALOG_SCHEMA_VERSION, BuildInfo.load());
        SqlProbe.update("UPDATE game SET status = 'ABANDONED' WHERE id = ?", gameId);

        assertEquals(Optional.empty(), registry.acquire(gameId));
        assertEquals(Optional.of("ABANDONED"), registry.statusOf(gameId));
    }

    @Test
    void acquireOnAnUnknownGameReturnsEmptyAndStatusOfSaysSo() {
        UUID unknown = UUID.randomUUID();

        assertEquals(Optional.empty(), registry.acquire(unknown));
        assertEquals(Optional.empty(), registry.statusOf(unknown),
                "statusOf must distinguish \"no such game\" from a real status, so startup can say which");
    }

    @Test
    void completeIsIdempotentAndPreservesTheOriginalEndedAt() {
        UUID gameId = registry.create(seed(), CatalogExporter.CATALOG_SCHEMA_VERSION, BuildInfo.load());
        registry.acquire(gameId).orElseThrow();

        registry.complete(gameId);
        String firstEndedAt = SqlProbe.queryString("SELECT ended_at::text FROM game WHERE id = ?", gameId);
        assertTrue(firstEndedAt != null, "complete must stamp ended_at");

        registry.complete(gameId);
        registry.complete(gameId);

        assertEquals("COMPLETED", SqlProbe.queryString("SELECT status FROM game WHERE id = ?", gameId));
        assertEquals(firstEndedAt, SqlProbe.queryString("SELECT ended_at::text FROM game WHERE id = ?", gameId),
                "re-completing must NOT rewrite ended_at — a resumed container that folds into an "
                        + "already-terminal state would otherwise relabel when the game actually ended");
    }

    private static Journal.Seed seed() {
        List<PlayerId> seats = List.of(Bootstrap.PLAYER_ONE, Bootstrap.PLAYER_TWO);
        return new Journal.Seed(TreePVector.from(seats), new Ruleset(false, HashTreePSet.empty()), 4242L);
    }
}
