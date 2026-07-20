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
     */
    void append(long firstSeq, Command command, List<Event> events);

    /** Every entry whose {@code firstSeq} is at least {@code seq}, in commit order. */
    List<Entry> entriesFrom(long seq);

    /** The number of committed entries (not events — one multi-event batch is one entry). */
    int size();
}
