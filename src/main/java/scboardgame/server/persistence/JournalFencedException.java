package scboardgame.server.persistence;

import scboardgame.server.host.Journal;

/**
 * This container's {@code epoch} lease was revoked, or another writer already owns a {@code seq}
 * this process tried to claim (persistence/plan.md §4 hurdle 3, P2 task 4). <b>Fatal and
 * non-retryable: two containers are live for one game</b>, and this one is the loser.
 *
 * <p>A distinct exception type — rather than a generic {@link java.sql.SQLException} or a flag on
 * one — because the correct handling is categorically different from every other append failure. A
 * retryable I/O failure rejects a single command and the game plays on (HTTP 503, "try that again").
 * A fencing failure means the process must <em>stop serving this game entirely</em> (HTTP 409, and
 * {@code ServerMain} begins shutdown so the orchestrator can reap the container): retrying would at
 * best fail forever, and continuing to serve reads would hand clients a state that another
 * container is actively moving on from.
 *
 * <p>Implements {@link Journal.Fenced}, a bare marker declared over in {@code host}, purely so
 * {@code GameHost} can classify this without importing {@code persistence} — which would invert the
 * package dependency and defeat the ArchUnit JDBC-confinement rule (plan.md §6 decision 6). The
 * marker carries no methods; this class is the only implementation in production code.
 *
 * <p>Detected on the container's <b>next write</b>, not by a heartbeat: the epoch check rides along
 * inside the append's own {@code WHERE} clause, on work the writer was doing anyway. That is the
 * whole reason the fencing scheme costs one column and one predicate rather than a background
 * lease-renewal thread.
 */
public final class JournalFencedException extends RuntimeException implements Journal.Fenced {

    private static final long serialVersionUID = 1L;

    public JournalFencedException(String message) {
        super(message);
    }
}
