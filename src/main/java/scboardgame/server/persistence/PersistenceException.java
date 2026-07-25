package scboardgame.server.persistence;

import java.sql.SQLException;

/**
 * The unchecked wrapper every {@code persistence} entry point turns a {@link SQLException} into
 * before it crosses the package boundary.
 *
 * <p>This exists because of an architectural constraint, not a stylistic preference.
 * {@code ArchitectureTest.jdbcIsConfinedToThePersistencePackage} forbids any class outside {@code
 * scboardgame.server.persistence} from depending on {@code java.sql..} (plan.md §6 decision 6) — and
 * a method that declares {@code throws SQLException} forces exactly that dependency on every caller,
 * since they must name the type to catch it. A checked {@code SQLException} on {@link GameRegistry}
 * or {@link PostgresJournal#load} would therefore make {@code ServerMain} fail the build. The rule
 * is doing precisely what it was written to do; this is the intended way through it.
 *
 * <p>{@link #getCause()} is always the original {@link SQLException}, so nothing diagnostic is lost —
 * {@code persistence}-internal code that wants to classify it (via {@code SqlErrors.isRetryable})
 * still can, and it is the only package allowed to.
 *
 * <p>Note the two failure paths that deliberately do <em>not</em> arrive here: {@link
 * JournalFencedException}, which callers must be able to distinguish and act on differently, and
 * {@code PostgresJournal.append}'s own {@code IllegalStateException}, which {@code GameHost} already
 * catches structurally as part of the definitive-append contract.
 */
public final class PersistenceException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    PersistenceException(String operation, SQLException cause) {
        super(operation + " failed (SQLState " + cause.getSQLState() + "): " + cause.getMessage(), cause);
    }

    /**
     * Runs {@code work}, wrapping any {@link SQLException} as a {@code PersistenceException} named
     * after {@code operation}. {@link JournalFencedException} and other unchecked exceptions pass
     * through untouched — a fencing failure must stay recognizable to its handler.
     */
    static <T> T wrapping(String operation, SqlSupplier<T> work) {
        try {
            return work.get();
        } catch (SQLException e) {
            throw new PersistenceException(operation, e);
        }
    }

    /** Work that may fail with a {@link SQLException}. */
    @FunctionalInterface
    interface SqlSupplier<T> {
        T get() throws SQLException;
    }
}
