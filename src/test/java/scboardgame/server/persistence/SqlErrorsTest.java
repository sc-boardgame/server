package scboardgame.server.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * {@link SqlErrors} (P1 task 7 / "Tests to write"): the classification table and the retry loop.
 * No database needed — every case constructs a {@link SQLException} directly with a chosen
 * {@code SQLState}, exactly the values a real Postgres driver reports (verified against pgjdbc's
 * documented SQLSTATE codes).
 */
class SqlErrorsTest {

    @Test
    void connectionExceptionClassIsRetryable() {
        assertTrue(SqlErrors.isRetryable(new SQLException("connection failure", "08006")));
        assertTrue(SqlErrors.isRetryable(new SQLException("connection does not exist", "08003")));
    }

    @Test
    void serializationFailureAndDeadlockAreRetryable() {
        assertTrue(SqlErrors.isRetryable(new SQLException("serialization failure", "40001")));
        assertTrue(SqlErrors.isRetryable(new SQLException("deadlock detected", "40P01")));
    }

    @Test
    void adminShutdownIsRetryable() {
        assertTrue(SqlErrors.isRetryable(new SQLException("admin shutdown", "57P01")));
    }

    @Test
    void uniqueViolationIsNeverRetryable() {
        assertFalse(SqlErrors.isRetryable(new SQLException("duplicate key", "23505")),
                "23505 should never even be reachable (ON CONFLICT DO NOTHING) — if it fires, "
                        + "it is a bug in the idempotency scheme, not something to paper over with a retry");
    }

    @Test
    void syntaxErrorIsNotRetryable() {
        assertFalse(SqlErrors.isRetryable(new SQLException("syntax error", "42601")));
    }

    @Test
    void aNullSqlStateIsNotRetryable() {
        assertFalse(SqlErrors.isRetryable(new SQLException("no sqlstate", (String) null)));
    }

    @Test
    void withRetriesReturnsImmediatelyOnSuccessWithoutAnyRetry() throws SQLException {
        AtomicInteger calls = new AtomicInteger();
        String result = SqlErrors.withRetries("test-op", () -> {
            calls.incrementAndGet();
            return "ok";
        });
        assertEquals("ok", result);
        assertEquals(1, calls.get(), "a successful first attempt must not retry at all");
    }

    @Test
    void withRetriesRetriesARetryableFailureAndThenSucceeds() throws SQLException {
        AtomicInteger calls = new AtomicInteger();
        String result = SqlErrors.withRetries("test-op", () -> {
            if (calls.incrementAndGet() < 2) {
                throw new SQLException("connection reset", "08006");
            }
            return "ok";
        });
        assertEquals("ok", result);
        assertEquals(2, calls.get());
    }

    @Test
    void withRetriesGivesUpAfterThreeAttemptsAndRethrowsTheOriginal() {
        AtomicInteger calls = new AtomicInteger();
        SQLException original = new SQLException("connection reset", "08006");
        SQLException thrown = org.junit.jupiter.api.Assertions.assertThrows(SQLException.class,
                () -> SqlErrors.withRetries("test-op", (Callable<Void>) () -> {
                    calls.incrementAndGet();
                    throw original;
                }));
        assertEquals(3, calls.get(), "must attempt exactly 3 times total before giving up");
        assertSame(original, thrown, "the original exception must be rethrown unchanged, never wrapped");
    }

    @Test
    void withRetriesDoesNotRetryANonRetryableFailure() {
        AtomicInteger calls = new AtomicInteger();
        SQLException original = new SQLException("duplicate key", "23505");
        SQLException thrown = org.junit.jupiter.api.Assertions.assertThrows(SQLException.class,
                () -> SqlErrors.withRetries("test-op", (Callable<Void>) () -> {
                    calls.incrementAndGet();
                    throw original;
                }));
        assertEquals(1, calls.get(), "a non-retryable failure must not be retried at all");
        assertSame(original, thrown);
    }

    /**
     * A fencing failure must survive {@link SqlErrors#withRetries} <b>with its type intact</b>, and
     * must not be retried.
     *
     * <p>This is a P2 regression test for a real bug found while wiring {@code
     * PostgresJournal.append}. {@code withRetries}' catch-all originally wrapped every non-SQL
     * exception in an {@code IllegalStateException} — including {@link JournalFencedException},
     * which {@code append} throws from inside the transaction to signal that another container owns
     * the game. The wrap erased the {@code Journal.Fenced} marker {@code GameHost} classifies on, so
     * a fenced container would have been told "transient — retry" (HTTP 503) rather than "stop"
     * (HTTP 409), and would have retried forever against a game it no longer owned. Without this
     * test, that only surfaces on a machine with Docker.
     */
    @Test
    void anUncheckedFailureIsRethrownUnchangedAndNeverRetried() throws Exception {
        JournalFencedException fenced = new JournalFencedException("another writer owns this game");
        AtomicInteger attempts = new AtomicInteger();

        JournalFencedException thrown = assertThrows(JournalFencedException.class, () ->
                SqlErrors.withRetries("append", () -> {
                    attempts.incrementAndGet();
                    throw fenced;
                }));

        assertSame(fenced, thrown,
                "the original exception must be rethrown unchanged — wrapping it destroys the "
                        + "Journal.Fenced marker GameHost classifies on");
        assertEquals(1, attempts.get(),
                "an unchecked failure is definitive, not transient: it must not be retried");
    }

    /** A checked non-SQL exception is still surfaced loudly rather than swallowed. */
    @Test
    void aCheckedNonSqlFailureIsStillWrappedLoudly() {
        IllegalStateException thrown = assertThrows(IllegalStateException.class, () ->
                SqlErrors.withRetries("probe", () -> {
                    throw new java.io.IOException("not a SQL failure at all");
                }));

        assertTrue(thrown.getMessage().contains("probe"),
                "the failure must name the operation, got: " + thrown.getMessage());
        assertInstanceOf(java.io.IOException.class, thrown.getCause());
    }
}
