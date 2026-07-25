package scboardgame.server.persistence;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;

/**
 * Owns the connection pool and the migrate-or-validate decision (persistence/plan.md P1 task 6).
 * Nothing else in the server constructs a {@link DataSource} — every session-level setting a
 * durable single-writer game needs (below) is applied exactly once, here, rather than being a
 * convention every call site has to remember.
 *
 * <h2>Settings applied to every pooled connection</h2>
 * <table>
 *   <caption>Session/pool settings and why they matter</caption>
 *   <tr><th>Setting</th><th>Value</th><th>Why</th></tr>
 *   <tr><td>{@code synchronous_commit}</td><td>{@code on} (left at the server default)</td>
 *       <td>{@code GameHost.submit} promises its caller the command is durable before returning.
 *           Turning this off would silently convert that promise into a lie.</td></tr>
 *   <tr><td>{@code statement_timeout}</td>
 *       <td>{@link PersistenceConfig#statementTimeoutMs()}, default {@value #STATEMENT_TIMEOUT_MS} ms
 *           — and {@value #MIGRATION_STATEMENT_TIMEOUT_MS} (unlimited) on the separate migration
 *           pool, see {@link #migrateOrValidate}</td>
 *       <td>A hung statement otherwise wedges the single writer thread, and with it the whole
 *           game.</td></tr>
 *   <tr><td>{@code idle_in_transaction_session_timeout}</td>
 *       <td>{@value #IDLE_IN_TRANSACTION_TIMEOUT_MS} ms</td>
 *       <td>Backstop against a leaked transaction pinning a connection indefinitely.</td></tr>
 *   <tr><td>{@code application_name}</td><td>{@code scbg-game-<gameId>}</td>
 *       <td>Makes {@code pg_stat_activity} legible when a specific game misbehaves.</td></tr>
 *   <tr><td>Hikari {@code maximumPoolSize}</td><td>{@value #MAX_POOL_SIZE}</td>
 *       <td>One writer plus occasional reads — this is not a web-scale connection pool.</td></tr>
 *   <tr><td>Hikari {@code connectionTimeout}</td><td>{@value #CONNECTION_TIMEOUT_MS} ms</td>
 *       <td>Bounded, and shorter than {@code statement_timeout} so pool exhaustion fails fast
 *           rather than compounding a stuck statement.</td></tr>
 *   <tr><td>JDBC {@code socketTimeout}</td><td>{@value #SOCKET_TIMEOUT_SECONDS} s</td>
 *       <td>Guards against a silently dead TCP connection (no RST, no FIN) blocking forever.</td></tr>
 *   <tr><td>JDBC {@code tcpKeepAlive}</td><td>{@code true}</td>
 *       <td>Helps detect a dead peer across a container restart.</td></tr>
 * </table>
 *
 * The session-level settings ({@code statement_timeout}, {@code idle_in_transaction_session_timeout},
 * {@code application_name}) are applied via Hikari's {@code connectionInitSql} rather than a
 * one-time {@code SET} after pool creation, specifically so they re-apply to every <em>replacement</em>
 * connection Hikari opens over the pool's lifetime — a connection recycled after an idle timeout or
 * a broken socket would otherwise silently lose them.
 */
public final class Database implements AutoCloseable {

    /** Hikari {@code maximumPoolSize} (task 6): one writer plus occasional reads. */
    private static final int MAX_POOL_SIZE = 4;

    /** Hikari {@code connectionTimeout}, in ms (task 6). */
    private static final long CONNECTION_TIMEOUT_MS = 3000;

    /**
     * The default Postgres {@code statement_timeout}, in ms (task 6). The value actually applied is
     * {@link PersistenceConfig#statementTimeoutMs()}, which defaults to this; the constant is kept
     * because the class javadoc's table documents the default.
     */
    private static final int STATEMENT_TIMEOUT_MS = 5000;

    /**
     * {@code statement_timeout} for the migration pool: {@code 0}, i.e. no limit. See
     * {@link #migrateOrValidate} for why a migration must not inherit the writer's timeout.
     */
    private static final int MIGRATION_STATEMENT_TIMEOUT_MS = 0;

    /** Postgres {@code idle_in_transaction_session_timeout}, in ms (task 6). */
    private static final int IDLE_IN_TRANSACTION_TIMEOUT_MS = 10_000;

    /** JDBC {@code socketTimeout}, in seconds — the pgjdbc property is seconds, not ms (task 6). */
    private static final int SOCKET_TIMEOUT_SECONDS = 10;

    private static final String MIGRATION_LOCATION = "classpath:db/migration";

    private final HikariDataSource dataSource;

    private Database(HikariDataSource dataSource) {
        this.dataSource = dataSource;
    }

    /**
     * Opens the pool against {@code config} and then either migrates or validates the schema per
     * {@code config.migrate()} (mapped from {@code SCBG_DB_MIGRATE}): {@code true} runs Flyway
     * {@code migrate()}; {@code false} runs {@code validate()} and <b>fails startup</b> — via an
     * unchecked exception, before this method returns a usable {@code Database} — on a validation
     * error, rather than starting a server pointed at a schema it does not actually match.
     *
     * @throws IllegalStateException if schema validation fails (only reachable when {@code
     *         config.migrate()} is {@code false})
     */
    public static Database open(PersistenceConfig config) {
        // Migration runs on its OWN short-lived pool, before the serving pool exists, specifically
        // so it is not subject to the serving pool's statement_timeout — see migrateOrValidate.
        try (HikariDataSource migrationPool = buildPool(config, MIGRATION_STATEMENT_TIMEOUT_MS)) {
            migrateOrValidate(migrationPool, config.migrate());
        }
        return new Database(buildPool(config, config.statementTimeoutMs()));
    }

    private static HikariDataSource buildPool(PersistenceConfig config, int statementTimeoutMs) {
        HikariConfig hikariConfig = new HikariConfig();
        hikariConfig.setJdbcUrl(config.url());
        hikariConfig.setUsername(config.user());
        hikariConfig.setPassword(config.password());
        hikariConfig.setMaximumPoolSize(MAX_POOL_SIZE);
        hikariConfig.setConnectionTimeout(CONNECTION_TIMEOUT_MS);

        String applicationName = "scbg-game-" + config.gameId().map(Object::toString).orElse("standalone");
        // Session-level settings applied to every pooled connection, including replacements
        // (see class javadoc) — a single Postgres simple-query execute() can carry several
        // semicolon-separated statements, so all three SETs go in one connectionInitSql.
        hikariConfig.setConnectionInitSql(
                "SET statement_timeout = " + statementTimeoutMs + "; "
                        + "SET idle_in_transaction_session_timeout = " + IDLE_IN_TRANSACTION_TIMEOUT_MS + "; "
                        + "SET application_name = '" + applicationName.replace("'", "''") + "';");

        // pgjdbc connection properties (task 6's JDBC-level settings), passed through as
        // dataSource properties — Hikari forwards these into DriverManager.getConnection even
        // when configured by jdbcUrl (no separate DataSource class needed).
        hikariConfig.addDataSourceProperty("socketTimeout", String.valueOf(SOCKET_TIMEOUT_SECONDS));
        hikariConfig.addDataSourceProperty("tcpKeepAlive", "true");

        return new HikariDataSource(hikariConfig);
    }

    /**
     * Runs Flyway on {@code dataSource}, which is deliberately a <b>separate, short-lived pool with
     * {@code statement_timeout} disabled</b>.
     *
     * <p>The serving pool applies its timeout through {@code connectionInitSql}, which Flyway's own
     * connections would inherit — so a migration taking longer than {@link #STATEMENT_TIMEOUT_MS}
     * would be killed mid-DDL with {@code 57014 query_canceled}. Today's {@code V1} runs in
     * milliseconds, so nothing would go wrong; the problem is what happens the first time someone
     * adds a {@code V2} that backfills a column across a large corpus. It would fail at exactly five
     * seconds, on a statement that works fine by hand, and the cause — a pool setting that exists to
     * protect the <em>game writer</em> — is nowhere near where anyone would look. Five seconds is the
     * right bound for a command on the HTTP path and completely wrong for a schema migration; they
     * are separate concerns and now have separate pools.
     */
    private static void migrateOrValidate(DataSource dataSource, boolean migrate) {
        Flyway flyway = Flyway.configure()
                .dataSource(dataSource)
                .locations(MIGRATION_LOCATION)
                .load();
        if (migrate) {
            flyway.migrate();
        } else {
            try {
                flyway.validate();
            } catch (FlywayException e) {
                throw new IllegalStateException(
                        "schema validation failed (SCBG_DB_MIGRATE=false) — either the database "
                                + "does not yet have V1__initial_persistence.sql applied, or it has "
                                + "drifted from what this build expects; set SCBG_DB_MIGRATE=true to "
                                + "apply pending migrations, or fix the database", e);
            }
        }
    }

    /** The pool. Only {@code persistence} code should ever call methods on it directly. */
    public DataSource dataSource() {
        return dataSource;
    }

    /**
     * Runs {@code work} inside one transaction: a connection is checked out, auto-commit disabled,
     * {@code work} invoked, then committed on normal return or rolled back if {@code work} throws
     * (checked or unchecked) — the connection is always returned to the pool afterwards. This is
     * the <b>only</b> place {@code setAutoCommit(false)}/{@code commit}/{@code rollback} appear in
     * the codebase; {@code PostgresJournal.append} (P2) builds its multi-statement transaction
     * directly on this rather than managing its own connection lifecycle, which is how
     * connection-leak bugs get written.
     *
     * @throws SQLException whatever {@code work} threw, or a failure acquiring/committing/rolling
     *         back the connection itself
     */
    public <T> T inTransaction(SqlFunction<T> work) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                T result = work.apply(connection);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                rollbackQuietly(connection, e);
                throw e;
            }
        }
    }

    private static void rollbackQuietly(Connection connection, Exception original) {
        try {
            connection.rollback();
        } catch (SQLException rollbackFailure) {
            // The original failure is what the caller needs to see and react to (e.g. classify
            // for retry via SqlErrors); a rollback that itself fails is almost always the
            // connection already being dead, which the original exception already reports one way
            // or another. Attach it instead of throwing a second, more confusing exception.
            original.addSuppressed(rollbackFailure);
        }
    }

    /** One piece of work run inside {@link #inTransaction}, given the transaction's connection. */
    @FunctionalInterface
    public interface SqlFunction<T> {
        T apply(Connection connection) throws SQLException;
    }

    /** Closes the pool. Idempotent per {@link HikariDataSource#close()}. */
    @Override
    public void close() {
        dataSource.close();
    }
}
