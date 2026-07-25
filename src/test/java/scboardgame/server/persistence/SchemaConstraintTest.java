package scboardgame.server.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The constraints {@code V1__initial_persistence.sql} declares, exercised against a real Postgres
 * (P1 task 9 / "Tests to write"). Requires Docker; skipped via {@link PostgresTestBase}'s gate
 * otherwise — see the P1 "As implemented" note.
 *
 * <p>Uses {@link PostgresTestBase#sharedDatabase()} (already migrated once for the whole suite)
 * and truncates before every test for isolation, per the class's own documented contract.
 */
class SchemaConstraintTest extends PostgresTestBase {

    @BeforeEach
    void truncate() {
        truncateSharedTables();
    }

    @Test
    void gameEntryWithZeroEventCountIsRejected() throws SQLException {
        try (Connection connection = sharedDatabase().dataSource().getConnection()) {
            UUID gameId = insertGame(connection, "PROVISIONING");

            SQLException failure = assertThrows(SQLException.class,
                    () -> insertEntry(connection, gameId, 1, 0));
            assertEquals("23514", failure.getSQLState(),
                    "expected a check_violation from game_entry_event_count_positive: " + failure.getMessage());
        }
    }

    @Test
    void duplicateGameIdAndFirstSeqIsRejected() throws SQLException {
        try (Connection connection = sharedDatabase().dataSource().getConnection()) {
            UUID gameId = insertGame(connection, "PROVISIONING");
            insertEntry(connection, gameId, 1, 1);

            SQLException failure = assertThrows(SQLException.class,
                    () -> insertEntry(connection, gameId, 1, 1));
            assertEquals("23505", failure.getSQLState(),
                    "expected a unique_violation from the (game_id, first_seq) primary key: " + failure.getMessage());
        }
    }

    @Test
    void anInvalidStatusIsRejected() throws SQLException {
        try (Connection connection = sharedDatabase().dataSource().getConnection()) {
            SQLException failure = assertThrows(SQLException.class,
                    () -> insertGame(connection, "NOT_A_REAL_STATUS"));
            assertEquals("23514", failure.getSQLState(),
                    "expected a check_violation from game_status_valid: " + failure.getMessage());
        }
    }

    @Test
    void deletingAGameCascadesToItsEntriesAndEvents() throws SQLException {
        try (Connection connection = sharedDatabase().dataSource().getConnection()) {
            UUID gameId = insertGame(connection, "PROVISIONING");
            insertEntry(connection, gameId, 1, 1);
            insertEvent(connection, gameId, 1, 1);

            assertEquals(1, countWhereGameId(connection, "game_entry", gameId));
            assertEquals(1, countWhereGameId(connection, "game_event", gameId));

            deleteGame(connection, gameId);

            assertEquals(0, countWhereGameId(connection, "game_entry", gameId),
                    "DELETE FROM game must cascade to game_entry (ON DELETE CASCADE)");
            assertEquals(0, countWhereGameId(connection, "game_event", gameId),
                    "DELETE FROM game must cascade through to game_event as well");
        }
    }

    // -- fixture helpers: minimal, direct JDBC inserts against the raw schema. Deliberately not
    // routed through any higher-level persistence type (there isn't one yet in P1) — these tests
    // are exercising the DDL's constraints themselves, not a future PostgresJournal (P2's job). --

    private static UUID insertGame(Connection connection, String status) throws SQLException {
        UUID id = UUID.randomUUID();
        String sql = "INSERT INTO game "
                + "(id, api_version, engine_version, server_version, catalog_schema_version, "
                + " players, ruleset, seed, status) "
                + "VALUES (?, 1, 'test', 'test', 1, '[\"player1\",\"player2\"]'::jsonb, '{}'::jsonb, 42, ?)";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, id);
            statement.setString(2, status);
            statement.executeUpdate();
        }
        return id;
    }

    private static void insertEntry(Connection connection, UUID gameId, long firstSeq, int eventCount)
            throws SQLException {
        String sql = "INSERT INTO game_entry (game_id, first_seq, event_count, actor, command, epoch) "
                + "VALUES (?, ?, ?, 'player1', '{}'::jsonb, 0)";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, gameId);
            statement.setLong(2, firstSeq);
            statement.setInt(3, eventCount);
            statement.executeUpdate();
        }
    }

    private static void insertEvent(Connection connection, UUID gameId, long seq, long entryFirstSeq)
            throws SQLException {
        String sql = "INSERT INTO game_event (game_id, seq, entry_first_seq, event) VALUES (?, ?, ?, '{}'::jsonb)";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, gameId);
            statement.setLong(2, seq);
            statement.setLong(3, entryFirstSeq);
            statement.executeUpdate();
        }
    }

    private static void deleteGame(Connection connection, UUID gameId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("DELETE FROM game WHERE id = ?")) {
            statement.setObject(1, gameId);
            statement.executeUpdate();
        }
    }

    private static long countWhereGameId(Connection connection, String table, UUID gameId) throws SQLException {
        try (PreparedStatement statement =
                connection.prepareStatement("SELECT count(*) FROM " + table + " WHERE game_id = ?")) {
            statement.setObject(1, gameId);
            try (ResultSet resultSet = statement.executeQuery()) {
                resultSet.next();
                return resultSet.getLong(1);
            }
        }
    }
}
