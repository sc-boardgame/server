package scboardgame.server.persistence;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import scboardgame.server.host.GameHost;
import scboardgame.server.host.GameStatus;

/**
 * Completion detection (persistence/plan.md P2 task 8): stamps {@code status = 'COMPLETED'} and
 * {@code ended_at} on the {@code game} row the first time a commit publishes a terminal state.
 *
 * <p>Installed as a {@code GameHost.onCommit} listener, which is the seam that lets this live in
 * {@code persistence} while {@code host} stays entirely free of persistence imports (plan.md §6
 * decision 6 — the ArchUnit JDBC-confinement rule would fail the build otherwise).
 *
 * <h2>The engine is the authority on "the game is over"</h2>
 * Terminality is read from {@link GameStatus#of} — i.e. from the flow stack's own {@code
 * Frame.GameOverFrame} — and nothing here re-implements or second-guesses a win condition. That is
 * the relay principle (architecture.md §1): the server observes the engine's verdict and records it;
 * it never computes one. A win rule that changes in the engine changes what gets recorded here with
 * no edit to this class, which is the entire point.
 *
 * <h2>Idempotence, twice over</h2>
 * <ol>
 *   <li><b>In this process</b>, via {@link #recorded}: a terminal state stays terminal, so every
 *       subsequent commit (and there can be some — an already-over game still processes and refuses
 *       commands) would otherwise re-issue the same {@code UPDATE} on every single commit forever.
 *   <li><b>Across processes</b>, via {@link GameRegistry#complete}'s own {@code WHERE status <>
 *       'COMPLETED'}: a container resumed onto an already-terminal state folds into {@code
 *       GameOverFrame} and — the moment anything commits — would re-stamp {@code ended_at} to the
 *       restart time. The in-process flag cannot help there, because it starts out false in a fresh
 *       process; the {@code WHERE} clause is what actually holds the line.
 * </ol>
 *
 * <h2>Never fails a commit</h2>
 * {@code GameHost.onCommit} already catches and logs a throwing listener, but this one also swallows
 * its own {@link PersistenceException} deliberately rather than relying on that outer net:
 * failing to <em>record</em> that a game ended must never make a durably-committed final move look
 * like it failed to the player who made it. The game is over either way; the row can be reconciled.
 */
public final class CompletionRecorder {

    private static final Logger LOG = LoggerFactory.getLogger(CompletionRecorder.class);

    private final GameRegistry registry;
    private final UUID gameId;
    private final AtomicBoolean recorded = new AtomicBoolean(false);

    public CompletionRecorder(GameRegistry registry, UUID gameId) {
        this.registry = registry;
        this.gameId = gameId;
    }

    /**
     * Installs this on {@code host} and, for the resume case, checks the state the host was
     * <em>constructed</em> with — a container resumed onto an already-terminal game may never commit
     * anything again (every command is refused once {@code GameOverFrame} is up), so waiting for a
     * commit that will never come would leave a finished game marked {@code ACTIVE} forever.
     */
    public void installOn(GameHost host) {
        host.onCommit(committed -> recordIfTerminal(GameStatus.of(committed.state())));
        recordIfTerminal(host.status());
    }

    /** The listener body: record on the first terminal observation, ignore every one after it. */
    void recordIfTerminal(GameStatus status) {
        if (status.phase() != GameStatus.Phase.GAME_OVER) {
            return;
        }
        if (!recorded.compareAndSet(false, true)) {
            return;
        }
        try {
            registry.complete(gameId);
            LOG.info("game {} reached GameOverFrame at round {} — recorded as COMPLETED",
                    gameId, status.round());
        } catch (PersistenceException e) {
            // Deliberately not rethrown — see the class javadoc. Reset the flag so a later commit
            // gets another chance to record it rather than the game staying ACTIVE forever because
            // of one transient failure.
            recorded.set(false);
            LOG.error("failed to record game {} as COMPLETED — the game is over regardless, and the "
                    + "next commit will retry the stamp", gameId, e);
        }
    }

    /** Whether this process has already recorded completion. Test/ops introspection. */
    public boolean hasRecorded() {
        return recorded.get();
    }
}
