package scboardgame.server.persistence;

import engine.catalog.CatalogExporter;
import java.util.UUID;
import org.junit.jupiter.api.Assumptions;
import org.testcontainers.DockerClientFactory;
import scboardgame.server.host.Journal;

/**
 * The bridge that lets a test outside this package (today {@code host.GameHostConcurrencyTest}) run
 * its existing body against a real {@link PostgresJournal} without duplicating either the test or
 * {@link PostgresTestBase}'s Docker gate.
 *
 * <p>{@code PostgresTestBase} gates via an inherited static {@code @BeforeAll}, which only works for
 * a test class that <em>extends</em> it. A parameterized test whose parameters span both an
 * in-memory and a database backend cannot extend it: doing so would skip the in-memory case too on a
 * machine without Docker, silently losing coverage that has nothing to do with the database. So the
 * gate is applied per-invocation instead, inside {@link #postgresJournalOrSkip}, which aborts only
 * the parameter that actually needs Docker.
 */
public final class JournalBackends {

    private JournalBackends() {
    }

    /**
     * Provisions a fresh game in the shared test container, acquires its lease, and returns a
     * {@link PostgresJournal} writing to it.
     *
     * <p>Aborts the calling test as <b>skipped</b> — not failed — when Docker is unavailable, using
     * the same {@link Assumptions#assumeTrue} mechanism and the same wide {@code Throwable} net
     * {@code PostgresTestBase} uses, so a probing failure can never surface as anything but a skip.
     *
     * <p>Each call provisions a <em>new</em> {@code game} row rather than truncating, so several
     * invocations can share the one container without stepping on each other, and without this
     * helper needing to know anything about the caller's isolation strategy.
     */
    public static Journal postgresJournalOrSkip(Journal.Seed seed) {
        Assumptions.assumeTrue(dockerAvailable(),
                "Docker is not available on this machine — skipping the PostgresJournal parameter "
                        + "(the in-memory parameter of this same test still runs)");
        Database db = PostgresTestBase.sharedDatabase();
        GameRegistry registry = new GameRegistry(db);
        UUID gameId = registry.create(seed, CatalogExporter.CATALOG_SCHEMA_VERSION, BuildInfo.load());
        GameRegistry.Lease lease = registry.acquire(gameId).orElseThrow(() ->
                new IllegalStateException("a freshly created game must be acquirable"));
        return PostgresJournal.create(db, gameId, lease.seed(), lease.epoch());
    }

    private static boolean dockerAvailable() {
        try {
            return DockerClientFactory.instance().isDockerAvailable();
        } catch (Throwable t) {
            return false;
        }
    }
}
