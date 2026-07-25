package scboardgame.server.persistence;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Shared Testcontainers harness for every DB-backed persistence test (P1 task 9). Two properties
 * are load-bearing on a machine with no Docker (this development machine, and possibly some CI
 * runners):
 *
 * <ol>
 *   <li><b>Docker-availability is gated with {@link Assumptions#assumeTrue}, checked before any
 *       container is ever touched.</b> {@link #gateOnDockerAvailability()} is the <em>only</em>
 *       thing this class does eagerly (it is a {@code static} {@code @BeforeAll}, so it runs
 *       before any subclass {@code @BeforeAll}/{@code @BeforeEach}/{@code @Test}); the container
 *       field itself stays {@code null} — no constructor called, no {@code start()} attempted —
 *       until a later method that only runs once the assumption has already passed. A machine
 *       without Docker therefore sees these tests reported as <em>skipped</em>, never failed and
 *       never hung waiting on a socket that will never answer.</li>
 *   <li><b>One singleton container for the whole suite</b>, not one per test class: a
 *       {@code static} field on this shared base, lazily started by
 *       {@link #ensureContainerStarted()} the first time any subclass needs it, and never
 *       explicitly stopped — Testcontainers' own Ryuk reaper container tears it down when the JVM
 *       exits. Postgres costs 2–5 seconds to start; doing that once for dozens of test classes
 *       instead of once per class is the difference between a fast suite and an unbearable one.</li>
 * </ol>
 *
 * <h2>Two databases inside one container, for two different needs</h2>
 * <ul>
 *   <li>{@link #sharedDatabase()} — migrated exactly once (lazily, on first use), reused by every
 *       test that just wants a schema to read/write against (chiefly {@code SchemaConstraintTest}).
 *       Subclasses that use it are responsible for calling {@link #truncateSharedTables()} from
 *       their own {@code @BeforeEach} for per-test isolation (by truncation, not re-migration —
 *       {@code TRUNCATE game RESTART IDENTITY CASCADE} cascades to both child tables).</li>
 *   <li>{@link #freshDatabaseConfig()} — creates a brand-new, still-empty sibling database inside
 *       the <em>same</em> container (a plain {@code CREATE DATABASE}, not a second container) for
 *       {@code MigrationTest}, which needs to drive Flyway's {@code migrate()}/{@code validate()}
 *       itself starting from nothing, without disturbing {@link #sharedDatabase()}'s tables or the
 *       tests running against them.</li>
 * </ul>
 */
public abstract class PostgresTestBase {

    private static final Logger LOG = LoggerFactory.getLogger(PostgresTestBase.class);

    // Matches docker-compose.yml (postgres:17-alpine); Flyway 10.20.1 supports PostgreSQL 17+.
    private static final DockerImageName POSTGRES_IMAGE = DockerImageName.parse("postgres:17-alpine");

    private static volatile PostgreSQLContainer<?> container;
    private static volatile Database sharedDatabase;

    /**
     * The gate. Declared exactly once, here, so every subclass inherits it rather than each having
     * to remember to add its own — a subclass that skips this and touches {@link #container()}
     * directly would defeat the entire point.
     */
    @BeforeAll
    static void gateOnDockerAvailability() {
        Assumptions.assumeTrue(dockerAvailable(),
                "Docker is not available on this machine — skipping DB-backed persistence tests "
                        + "(they remain unverified against a real Postgres until run somewhere with Docker)");
    }

    private static boolean dockerAvailable() {
        try {
            boolean available = DockerClientFactory.instance().isDockerAvailable();
            if (!available) {
                logUnderlyingSkipReason();
            }
            return available;
        } catch (Throwable t) {
            // isDockerAvailable() is documented to return false rather than throw, but this is the
            // one place in the whole harness where "Docker isn't there" absolutely must not
            // surface as anything other than a skip, so the net is deliberately as wide as
            // Throwable rather than a narrower exception type.
            LOG.warn("Docker availability probe itself threw unexpectedly (rather than returning "
                    + "false, as isDockerAvailable() is documented to do) — treating this as "
                    + "\"Docker unavailable\" so DB-backed tests skip cleanly, but this is worth "
                    + "investigating rather than assuming it means the same thing as no Docker at all.",
                    t);
            return false;
        }
    }

    /**
     * {@link DockerClientFactory#isDockerAvailable()} collapses every failure mode — "no Docker
     * installed on this machine at all" and "Docker is installed and running but Testcontainers
     * can't talk to it" (API version mismatch, permission denied on the socket, daemon down) —
     * into the identical {@code false}, and JUnit then reports the identical bare SKIPPED for
     * both. That collapse is exactly why this suite's Docker-vs-Docker-29 incompatibility ("client
     * version 1.32 is too old") went unnoticed for as long as it did: the underlying exception was
     * real and specific, but nothing surfaced it anywhere {@code ./gradlew test} prints by default
     * (only {@code --info} shows it, and only from Testcontainers' own logger, several strategies
     * deep in the log).
     *
     * <p>{@link DockerClientFactory#client()} fails fast from a cached failure once the probe has
     * already run (see its source: {@code cachedClientFailure} is stashed and rethrown, not
     * re-derived), so calling it again here does not re-probe Docker or slow anything down — it
     * just recovers the real exception so it can be logged at WARN, which Gradle's default test
     * logging does surface. A genuinely Docker-less machine will log something like "Cannot
     * connect to the Docker daemon"; a present-but-broken one will log the actual incompatibility.
     * Either way, the next person sees why, not just that.
     */
    private static void logUnderlyingSkipReason() {
        try {
            DockerClientFactory.instance().client();
        } catch (Throwable t) {
            LOG.warn("DB-backed persistence tests are skipping because Testcontainers reports "
                    + "Docker as unavailable. If Docker is genuinely not installed/running here, "
                    + "this is expected. If Docker IS installed and running, this is NOT a real "
                    + "\"no Docker\" case — something is broken and needs fixing, not skipping. "
                    + "Underlying reason: {}", t.toString(), t);
        }
    }

    /** The one shared container, starting it on first use. Never call before the {@code @BeforeAll} gate has run. */
    protected static synchronized PostgreSQLContainer<?> container() {
        if (container == null) {
            @SuppressWarnings("resource") // deliberately never closed — see class javadoc point 2
            PostgreSQLContainer<?> fresh = new PostgreSQLContainer<>(POSTGRES_IMAGE);
            fresh.start();
            container = fresh;
        }
        return container;
    }

    /** A {@link PersistenceConfig} pointed at {@link #container()}'s default database. */
    protected static PersistenceConfig sharedConfig(boolean migrate) {
        PostgreSQLContainer<?> c = container();
        return new PersistenceConfig(PersistenceConfig.Mode.POSTGRES, c.getJdbcUrl(), c.getUsername(),
                c.getPassword(), Optional.empty(), migrate, 5000);
    }

    /** The shared, migrated-exactly-once {@link Database} — see class javadoc. */
    protected static synchronized Database sharedDatabase() {
        if (sharedDatabase == null) {
            sharedDatabase = Database.open(sharedConfig(true));
        }
        return sharedDatabase;
    }

    /**
     * Per-test isolation for anything built on {@link #sharedDatabase()}: truncates {@code game}
     * (cascading, per the schema's {@code ON DELETE CASCADE} FKs, to {@code game_entry} and {@code
     * game_event}) and restarts its identity sequence — cheaper than re-running Flyway per test,
     * and sufficient since nothing in this schema depends on sequence values surviving a test.
     * Subclasses call this from their own {@code @BeforeEach}.
     */
    protected static void truncateSharedTables() {
        try (Connection connection = sharedDatabase().dataSource().getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("TRUNCATE game RESTART IDENTITY CASCADE");
        } catch (SQLException e) {
            throw new IllegalStateException("failed to truncate shared test tables", e);
        }
    }

    /**
     * Creates a brand-new, empty database inside {@link #container()} (a {@code CREATE DATABASE}
     * against the container's own maintenance connection — not a second container) and returns a
     * {@link PersistenceConfig} pointed at it with the given {@code migrate} flag, so the caller
     * (chiefly {@code MigrationTest}) can drive {@code Database.open}/Flyway itself, starting from
     * a schema that is genuinely empty regardless of what other test classes have already done to
     * {@link #sharedDatabase()} in this same suite run.
     */
    protected static PersistenceConfig freshDatabaseConfig(boolean migrate) {
        PostgreSQLContainer<?> c = container();
        String databaseName = "fresh_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection admin = DriverManager.getConnection(c.getJdbcUrl(), c.getUsername(), c.getPassword());
                Statement statement = admin.createStatement()) {
            statement.execute("CREATE DATABASE " + databaseName);
        } catch (SQLException e) {
            throw new IllegalStateException("failed to create fresh test database " + databaseName, e);
        }
        return new PersistenceConfig(PersistenceConfig.Mode.POSTGRES, withDatabaseName(c.getJdbcUrl(), databaseName),
                c.getUsername(), c.getPassword(), Optional.empty(), migrate, 5000);
    }

    /** Swaps the database-name path segment of a JDBC URL like {@code jdbc:postgresql://host:port/name?query}. */
    private static String withDatabaseName(String jdbcUrl, String databaseName) {
        int lastSlash = jdbcUrl.lastIndexOf('/');
        int queryStart = jdbcUrl.indexOf('?', lastSlash);
        String prefix = jdbcUrl.substring(0, lastSlash + 1);
        String suffix = queryStart >= 0 ? jdbcUrl.substring(queryStart) : "";
        return prefix + databaseName + suffix;
    }
}
