package scboardgame.server.host;

import engine.command.Command;
import engine.event.Event;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * S1's in-memory {@link Journal}: entries live only for the process's lifetime. Durable-file
 * backing is S6's job, behind this same interface (architecture.md §7's "first-draft cut").
 *
 * <p>{@code append} is only ever called from {@code GameHost}'s single writer thread, but {@link
 * #entriesFrom(long)}/{@link #size()} are read from arbitrary threads (tests, and eventually HTTP
 * handlers), so the backing list is a {@link CopyOnWriteArrayList} — appends are rare relative to
 * reads and a snapshot iterator is exactly what a concurrent reader wants here.
 */
public final class InMemoryJournal implements Journal {

    private final Seed seed;
    private final CopyOnWriteArrayList<Entry> entries = new CopyOnWriteArrayList<>();

    public InMemoryJournal(Seed seed) {
        this.seed = seed;
    }

    @Override
    public Seed seed() {
        return seed;
    }

    @Override
    public void append(long firstSeq, Command command, List<Event> events) {
        entries.add(new Entry(firstSeq, command, List.copyOf(events)));
    }

    @Override
    public List<Entry> entriesFrom(long seq) {
        return entries.stream().filter(entry -> entry.firstSeq() >= seq).toList();
    }

    @Override
    public int size() {
        return entries.size();
    }
}
