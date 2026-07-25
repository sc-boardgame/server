package scboardgame.server.persistence;

import java.sql.SQLException;
import java.util.concurrent.Callable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Retry classification for {@link SQLException} (persistence/plan.md P1 task 7). A transient
 * network/connection failure is worth one automatic retry; a constraint or syntax error never is.
 *
 * <h2>Why retries are safe here and nowhere else in the codebase</h2>
 * A retry is only ever safe when the retried operation is <b>idempotent</b> — otherwise a retry
 * after an ambiguous failure (hurdle 2, plan.md §4) risks double-executing a side effect that did
 * in fact already take hold. {@code PostgresJournal.append} (P2) is built idempotent from the start
 * specifically so it can be wrapped in {@link #withRetries}: its entry insert is {@code
 * PRIMARY KEY (game_id, first_seq)} + {@code ON CONFLICT DO NOTHING}, so re-running it after a
 * network blip that may or may not have committed the first attempt either no-ops (already
 * committed) or performs the one real write (wasn't committed) — never both. Nothing else in this
 * codebase should reach for {@code withRetries}; a non-idempotent operation retried this way can
 * silently corrupt state instead of merely failing loudly.
 *
 * <h2>Classification table (plan.md P1 task 7)</h2>
 * <table>
 *   <caption>SQLState classes and their retry policy</caption>
 *   <tr><th>SQLState</th><th>Meaning</th><th>Policy</th></tr>
 *   <tr><td>{@code 08*}</td><td>connection exception</td><td>Retry.</td></tr>
 *   <tr><td>{@code 40001} / {@code 40P01}</td><td>serialization failure / deadlock</td>
 *       <td>Retry, logged at WARN — should not occur with this codebase's single writer per
 *           game, so seeing it at all is itself worth flagging.</td></tr>
 *   <tr><td>{@code 57P01}</td><td>admin shutdown (e.g. failover)</td><td>Retry.</td></tr>
 *   <tr><td>{@code 23505}</td><td>unique violation</td>
 *       <td>Never retryable — and should never be reachable at all, since {@code append}'s insert
 *           uses {@code ON CONFLICT DO NOTHING} precisely to avoid ever raising this. If it
 *           surfaces anyway, that is a bug in the idempotency scheme, not a transient fault.</td></tr>
 *   <tr><td>everything else</td><td>constraint, syntax, auth, …</td>
 *       <td>Definitive failure — no retry.</td></tr>
 * </table>
 */
public final class SqlErrors {

    private static final Logger LOG = LoggerFactory.getLogger(SqlErrors.class);

    /**
     * Deterministic (no jitter, so tests are reproducible) backoff before each subsequent attempt.
     * {@link #MAX_ATTEMPTS} fixes the total attempt count at 3 (per the P1 "Tests to write" table:
     * "withRetries gives up after 3 attempts"), which needs only two inter-attempt gaps — {@code
     * BACKOFFS_MS[0]} before attempt 2, {@code BACKOFFS_MS[1]} before attempt 3. The third entry is
     * kept so the table still reads as the full 50/200/500ms progression task 7 specifies; it is
     * simply never consumed at the current {@link #MAX_ATTEMPTS}, and would become reachable if
     * that constant is ever raised.
     */
    private static final long[] BACKOFFS_MS = {50, 200, 500};

    private static final int MAX_ATTEMPTS = 3;

    private SqlErrors() {
    }

    /** @return whether {@code e} is transient and safe to retry (see the class-level table). */
    public static boolean isRetryable(SQLException e) {
        String sqlState = e.getSQLState();
        if (sqlState == null) {
            return false;
        }
        if (sqlState.startsWith("08")) {
            return true; // connection exception class
        }
        if (sqlState.equals("40001") || sqlState.equals("40P01")) {
            return true; // serialization failure / deadlock detected
        }
        return sqlState.equals("57P01"); // admin shutdown (e.g. failover)
    }

    /**
     * Runs {@code work} up to {@value #MAX_ATTEMPTS} times total, retrying only on a {@link
     * SQLException} that {@link #isRetryable} accepts, with the deterministic backoff described at
     * {@link #BACKOFFS_MS}. Every retry is logged at WARN naming {@code operation} and the
     * offending {@code SQLState} — <b>a silent retry is an invisible outage</b>. On a non-retryable
     * failure, or after the final attempt, the original {@link SQLException} is rethrown unchanged
     * (never wrapped) so a caller's existing {@code catch (SQLException)} handling still applies.
     *
     * @throws SQLException the original exception from the final attempt
     */
    public static <T> T withRetries(String operation, Callable<T> work) throws SQLException {
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                return work.call();
            } catch (SQLException e) {
                boolean lastAttempt = attempt == MAX_ATTEMPTS;
                if (!isRetryable(e) || lastAttempt) {
                    throw e;
                }
                long backoffMs = BACKOFFS_MS[attempt - 1];
                LOG.warn("retrying {} after SQLState {} (attempt {}/{}, waiting {} ms): {}",
                        operation, e.getSQLState(), attempt, MAX_ATTEMPTS, backoffMs, e.getMessage());
                sleep(backoffMs);
            } catch (RuntimeException e) {
                // Rethrown UNCHANGED, and never retried. Wrapping an already-unchecked exception
                // would add nothing and destroy its type — which P2 proved is not hypothetical:
                // `PostgresJournal.append` signals a fencing failure by throwing
                // `JournalFencedException` (a RuntimeException) from inside the transaction, and an
                // earlier version of this method wrapped it in IllegalStateException. That erased
                // the `Journal.Fenced` marker `GameHost` classifies on, so a fenced container would
                // have been told "transient, retry" (HTTP 503) instead of "another writer owns this
                // game, stop" (HTTP 409) — and would have retried forever against a game it no
                // longer owned. Not retrying is equally deliberate: an unchecked exception from
                // `work` is a definitive logic failure, not a transient fault.
                throw e;
            } catch (Exception e) {
                // Callable<T>#call() is declared to throw any Exception; SQLException and unchecked
                // exceptions are handled above, so anything reaching here is a checked exception
                // this codebase never throws from `work`. Surfacing it as an unchecked failure
                // (rather than silently swallowing it) makes a future misuse loud instead of
                // mysterious.
                throw new IllegalStateException(
                        "unexpected non-SQL failure during " + operation, e);
            }
        }
        // Unreachable: the loop body always either returns or throws before falling through.
        throw new IllegalStateException("withRetries exhausted its loop without returning or throwing");
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while backing off before a SQL retry", e);
        }
    }
}
