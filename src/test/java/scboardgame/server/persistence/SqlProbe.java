package scboardgame.server.persistence;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * A tiny read/write helper the P2 database-backed tests use to look at (and occasionally perturb)
 * the rows {@code PostgresJournal}/{@code GameRegistry} wrote, without every test class repeating
 * the same try-with-resources JDBC boilerplate.
 *
 * <p>Deliberately queries the tables <b>directly</b> rather than going back through the production
 * classes: a test that verified {@code PostgresJournal}'s writes by calling {@code
 * PostgresJournal}'s own readers could pass with a consistently-wrong schema mapping. Reading the
 * raw columns is what makes assertions like "{@code count(game_event) == sum(event_count)}" mean
 * anything.
 *
 * <p>Always runs against {@link PostgresTestBase#sharedDatabase()}, so it must only be called from a
 * test that has already passed the Docker gate.
 */
final class SqlProbe {

    private SqlProbe() {
    }

    private static Connection connection() throws SQLException {
        return PostgresTestBase.sharedDatabase().dataSource().getConnection();
    }

    /** A single-column single-row {@code int} query (counts, sums, epochs). */
    static int queryInt(String sql, Object... args) {
        return query(sql, rows -> rows.getInt(1), args).get(0);
    }

    /** A single-column single-row {@code long} query. */
    static long queryLong(String sql, Object... args) {
        return query(sql, rows -> rows.getLong(1), args).get(0);
    }

    /** A single-column single-row {@code String} query; may return {@code null} for a SQL NULL. */
    static String queryString(String sql, Object... args) {
        return query(sql, rows -> rows.getString(1), args).get(0);
    }

    /** Every row's first column as a {@code long}, in the query's own order. */
    static List<Long> queryLongs(String sql, Object... args) {
        return query(sql, rows -> rows.getLong(1), args);
    }

    /** Every row's first column as a {@code String}, in the query's own order. */
    static List<String> queryStrings(String sql, Object... args) {
        return query(sql, rows -> rows.getString(1), args);
    }

    /** Runs a statement for its side effect (a fencing epoch bump, a status flip) and returns the update count. */
    static int update(String sql, Object... args) {
        try (Connection connection = connection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, args);
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("probe update failed: " + sql, e);
        }
    }

    /** Runs raw DDL/DML with no parameters. */
    static void execute(String sql) {
        try (Connection connection = connection();
                Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (SQLException e) {
            throw new IllegalStateException("probe execute failed: " + sql, e);
        }
    }

    private static <T> List<T> query(String sql, RowReader<T> reader, Object... args) {
        try (Connection connection = connection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, args);
            try (ResultSet rows = statement.executeQuery()) {
                List<T> results = new ArrayList<>();
                while (rows.next()) {
                    results.add(reader.read(rows));
                }
                return results;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("probe query failed: " + sql, e);
        }
    }

    private static void bind(PreparedStatement statement, Object... args) throws SQLException {
        for (int i = 0; i < args.length; i++) {
            statement.setObject(i + 1, args[i]);
        }
    }

    @FunctionalInterface
    private interface RowReader<T> {
        T read(ResultSet rows) throws SQLException;
    }
}
