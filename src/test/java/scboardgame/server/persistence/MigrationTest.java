package scboardgame.server.persistence;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;

/**
 * {@link Database}'s Flyway migrate-or-validate decision, against a real Postgres (P1 task 9 /
 * "Tests to write"). Requires Docker; skipped via {@link PostgresTestBase}'s gate otherwise — see
 * the P1 "As implemented" note for why these have not been run against a real database on this
 * development machine.
 *
 * <p>Each test gets its own brand-new, empty <em>database</em> inside the one shared container
 * ({@link PostgresTestBase#freshDatabaseConfig}) rather than reusing {@link
 * PostgresTestBase#sharedDatabase()} — this class is specifically exercising Flyway's
 * migrate-from-nothing behavior, which would be meaningless (or actively disturb other test
 * classes) against a database other tests have already migrated and written rows into.
 */
class MigrationTest extends PostgresTestBase {

    @Test
    void migratingAnEmptyDatabaseCreatesAllThreeTablesAndTheIndex() throws SQLException {
        PersistenceConfig config = freshDatabaseConfig(true);
        try (Database db = Database.open(config)) {
            assertSchemaObjectsExist(db);
        }
    }

    @Test
    void migratingTwiceIsANoOpAndValidateThenPasses() throws SQLException {
        PersistenceConfig migrateConfig = freshDatabaseConfig(true);

        try (Database first = Database.open(migrateConfig)) {
            assertSchemaObjectsExist(first);
        }

        // Re-open Database.open against the SAME (now-migrated) database with migrate = true
        // again: Flyway sees V1 already applied to this schema and applies nothing further — a
        // no-op that must succeed, not a failed attempt to re-create tables that already exist.
        try (Database second = Database.open(migrateConfig)) {
            assertSchemaObjectsExist(second);
        }

        // And now migrate = false (validate): must pass, since the schema matches exactly what
        // V1__initial_persistence.sql describes and nothing is pending.
        PersistenceConfig validateConfig = withMigrate(migrateConfig, false);
        try (Database third = Database.open(validateConfig)) {
            assertSchemaObjectsExist(third);
        }
    }

    private static PersistenceConfig withMigrate(PersistenceConfig config, boolean migrate) {
        return new PersistenceConfig(config.mode(), config.url(), config.user(), config.password(),
                config.gameId(), migrate, config.statementTimeoutMs());
    }

    private static void assertSchemaObjectsExist(Database db) throws SQLException {
        try (Connection connection = db.dataSource().getConnection()) {
            assertRegclassExists(connection, "public.game");
            assertRegclassExists(connection, "public.game_entry");
            assertRegclassExists(connection, "public.game_event");
            assertRegclassExists(connection, "public.chat_message");
            assertRegclassExists(connection, "public.game_status_created_idx");
        }
    }

    /** {@code to_regclass} resolves any relation kind by qualified name — table or index alike. */
    private static void assertRegclassExists(Connection connection, String qualifiedName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT to_regclass(?) IS NOT NULL")) {
            statement.setString(1, qualifiedName);
            try (ResultSet resultSet = statement.executeQuery()) {
                assertTrue(resultSet.next() && resultSet.getBoolean(1),
                        qualifiedName + " should exist after V1__initial_persistence.sql migrates");
            }
        }
    }
}
