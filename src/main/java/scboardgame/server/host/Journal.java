package scboardgame.server.host;

import engine.command.Command;
import engine.event.Event;
import engine.state.PlayerId;
import engine.state.Ruleset;
import java.util.List;
import org.pcollections.PVector;

/**
 * The append-only command journal (architecture.md §7): the ordered {@code (seq, Command, events)}
 * record of everything that produced {@code GameHost}'s current {@code GameState}, plus the
 * re-foldable seed record that anchors it ({@code {players, ruleset, seed}} for {@code
 * GameState.newGame} — architecture.md §7's "the initial state is itself now just three numbers").
 * Folding {@link #seed()} through {@code GameState.newGame} and then every {@link Entry} in order
 * through {@code Engine.reduce} reproduces {@code current} exactly, by the engine's own
 * determinism guarantee.
 *
 * <p>Behind an interface so S6 can swap in a durable-file-backed implementation without touching
 * {@code GameHost}; {@link InMemoryJournal} is the only implementation S1 needs.
 */
public interface Journal {

    /**
     * One committed batch: {@code command} reduced to {@code events}, occupying the contiguous
     * seq run {@code [firstSeq, firstSeq + events.size())}.
     */
    record Entry(long firstSeq, Command command, List<Event> events) {
    }

    /**
     * The re-foldable seed a fresh {@code GameState.newGame(players, ruleset, seed)} call was
     * built from (architecture.md §7) — deliberately not a serialized {@code GameState}, so the
     * journal survives an engine bug-fix and never freezes Setup's RNG outcomes or a
     * {@code serialVersionUID}.
     */
    record Seed(PVector<PlayerId> players, Ruleset ruleset, long seed) {
    }

    /** The seed record this journal re-folds from. Fixed for the journal's lifetime. */
    Seed seed();

    /**
     * Appends one committed batch. Callers (only {@code GameHost}'s single writer) must assign a
     * contiguous {@code firstSeq}-based run that never overlaps a previous entry's.
     *
     * <p><b>{@code append} must be definitive</b> (persistence/plan.md §4 hurdle 2, P2 task 3): it
     * must never return or throw leaving "did it commit?" unanswered. Either the batch is durable
     * when this returns normally, or — if it throws — the batch is <em>known</em> not to be durable
     * and the {@code firstSeq} run it was given is still unclaimed. {@code GameHost} relies on
     * exactly this to roll its {@code nextSeq} counter back over a failed append (P2 task 6): a
     * "maybe it committed" outcome would make that rollback re-issue a seq that is already durable,
     * silently forking the total order. A local fsync gives this for free; a network round trip does
     * not, which is why {@code persistence.PostgresJournal.append} goes to the trouble of an
     * explicit disambiguation query rather than guessing at an update count.
     *
     * @throws RuntimeException if the batch could not be made durable, having established that it
     *         definitively was not. Implement {@link Fenced} on that exception if the cause is
     *         another writer owning this game.
     */
    void append(long firstSeq, Command command, List<Event> events);

    /**
     * Marker for the exception an {@link #append} throws when the failure is <b>fencing</b> — this
     * process's lease on the game was revoked, or another writer already owns the seq it tried to
     * claim (persistence/plan.md §4 hurdle 3). Distinct from a transient I/O failure because the
     * handling differs completely: a transient failure rejects one command and the game plays on,
     * whereas a fencing failure means two containers are live for one game and <em>this</em> one
     * must stop serving it.
     *
     * <p>It is a bare marker interface, declared here in {@code host} rather than being the
     * concrete {@code persistence.JournalFencedException} type, purely so {@code GameHost} can
     * classify the failure without importing {@code persistence} — the same reason {@code
     * GameHost.onCommit} exists (P2 task 8). {@code host} depending on {@code persistence} would
     * invert the package dependency and break the ArchUnit JDBC confinement rule's whole premise.
     */
    interface Fenced {
    }

    /** Every entry whose {@code firstSeq} is at least {@code seq}, in commit order. */
    List<Entry> entriesFrom(long seq);

    /** The number of committed entries (not events — one multi-event batch is one entry). */
    int size();
}
