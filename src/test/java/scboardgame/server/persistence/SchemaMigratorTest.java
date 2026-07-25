package scboardgame.server.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import org.junit.jupiter.api.Test;

/**
 * The migrate-and-exit path {@code deploy/db-init/job.yaml} runs, exercised against a real, empty
 * database.
 *
 * <p>This is the one piece of the deployment with no other coverage: game containers all run
 * {@code validate}, so nothing else in the suite proves that <em>something</em> can put the schema
 * there in the first place. Without it, the first game on a fresh cluster fails at startup with a
 * Flyway validation error and no indication that a step was missed.
 *
 * <p>The {@code main} method's argument checks are not exercised here — it calls {@link
 * System#exit}, which would take the test JVM with it. What is tested is the behaviour those checks
 * guard: opening a pool with {@code migrate=true} against an empty database creates the schema, and
 * opening one with {@code migrate=false} against an empty database fails.
 *
 * <p><b>Skips without Docker.</b>
 */
class SchemaMigratorTest extends PostgresTestBase {

    @Test
    void migratingAnEmptyDatabaseCreatesTheSchema() throws Exception {
        PersistenceConfig config = freshDatabaseConfig(true);

        try (Database ignored = Database.open(config)) {
            assertTrue(tableExists(config, "game"),
                    "the `game` table must exist after a migrate run — this is the whole job");
            assertTrue(tableExists(config, "game_entry"));
            assertTrue(tableExists(config, "flyway_schema_history"));
        }
    }

    @Test
    void migratingIsIdempotentSoTheJobCanBeReRun() throws Exception {
        PersistenceConfig config = freshDatabaseConfig(true);

        try (Database ignored = Database.open(config)) {
            // first run creates it
        }
        int afterFirst = appliedMigrations(config);

        try (Database ignored = Database.open(config)) {
            // re-running the Job against an already-current schema must be a no-op, not an error:
            // `oc apply` of a Job people will inevitably run twice.
        }

        assertEquals(afterFirst, appliedMigrations(config),
                "a second migrate run must apply nothing new");
    }

    @Test
    void aGameContainerAgainstAnUnmigratedDatabaseFailsFast() {
        // The gap db-init exists to close, pinned as a test: validate against an empty database is
        // a startup failure, which is correct — but it is also why SOMETHING has to migrate first.
        PersistenceConfig config = freshDatabaseConfig(false);

        assertThrows(RuntimeException.class, () -> Database.open(config).close(),
                "a container that validates against an empty schema must refuse to start");
    }

    private static boolean tableExists(PersistenceConfig config, String table) throws Exception {
        try (Connection connection = DriverManager.getConnection(config.url(), config.user(), config.password());
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(
                     "SELECT to_regclass('public." + table + "') IS NOT NULL AS present")) {
            return rows.next() && rows.getBoolean("present");
        }
    }

    private static int appliedMigrations(PersistenceConfig config) throws Exception {
        try (Connection connection = DriverManager.getConnection(config.url(), config.user(), config.password());
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(
                     "SELECT count(*) AS n FROM flyway_schema_history WHERE success")) {
            return rows.next() ? rows.getInt("n") : -1;
        }
    }
}
