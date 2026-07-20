package scboardgame.server.host;

import engine.Engine;
import engine.EngineImpl;
import engine.ReduceResult;
import engine.catalog.Catalog;
import engine.command.Command;
import engine.command.Rejection;
import engine.event.Event;
import engine.state.GameState;
import engine.state.PlayerId;
import engine.view.EventRedactor;
import engine.view.PlayerView;
import engine.view.RedactedEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The single stateful object (architecture.md §2.1): owns the one authoritative {@code
 * GameState}, the single-writer command pipeline that applies commands in one total order, the
 * append-only {@link Journal}, and the {@link Subscriber} registry the fan-out step feeds.
 *
 * <p><b>Single-writer, many-reader (architecture.md §2.2).</b> Every {@link #submit(PlayerId,
 * Command)} is enqueued onto one single-threaded {@link ExecutorService} — the only place {@code
 * reduce} ever runs, the only place {@link #current} is ever written, the only place a global
 * {@code seq} is assigned, and the only place a raw {@link Event} is turned into a {@link
 * RedactedEvent} (fan-out). Reads ({@link #viewFor}, {@link #legalCommands}, {@link #status}) never
 * touch the writer thread at all: each takes one {@code current.get()} (a single volatile read of
 * an immutable {@link Committed} snapshot) and computes against it on the calling thread, so a
 * reader can never observe a torn state — at worst a slightly stale-but-consistent one.
 *
 * <p><b>The {@code (state, watermark)} pair (S5 Hazard A).</b> {@link #current} holds not just the
 * {@code GameState} but a {@link Committed} bundling it with the highest journal {@code seq} that
 * state already reflects. Bundling both behind the one {@code AtomicReference} — rather than a
 * separate {@code GameState} reference and a separate {@code seq} counter read independently — is
 * what lets {@link #viewWithWatermark} hand a bootstrap/reconnect client a {@code (view, seq)} pair
 * that can never disagree: reading them from two different atomics would leave a window where a
 * commit lands between the two reads, producing a watermark that outruns (or trails) the view it's
 * paired with — exactly the gap/duplicate hazard {@code GET /api/view} exists to prevent.
 */
public final class GameHost implements AutoCloseable {

    /** The outcome of {@link #submit(PlayerId, Command)}. */
    public sealed interface SubmitResult permits Accepted, Refused {
    }

    /**
     * The command was accepted: {@code firstSeq} is the first global seq of the (possibly
     * multi-event) contiguous batch it produced, and {@code callerEvents} is that same batch
     * redacted for the {@code actor} who submitted it — never a raw {@link Event}.
     */
    public record Accepted(long firstSeq, List<RedactedEvent> callerEvents) implements SubmitResult {
    }

    /** The command was refused; {@code current}/the seq counter/the journal are all left exactly as they were. */
    public record Refused(Rejection rejection) implements SubmitResult {
    }

    /**
     * The published state bundled with the highest journal {@code seq} it already reflects
     * (S5 Hazard A, architecture.md §5.4/§6): the single unit ever behind {@link #current}, so a
     * reader that takes one {@link AtomicReference#get()} always sees a {@code (state, watermark)}
     * pair that came from the very same commit — never a watermark read a moment after (or before)
     * the state it's paired with, which is what would let a client resume the live stream either
     * past an event its bootstrap snapshot never showed (a silent gap) or duplicate one it did.
     * {@code lastSeq} is {@code 0} before any command has ever been accepted (no journal entry
     * exists yet, so there is nothing to resume past).
     */
    private record Committed(GameState state, long lastSeq) {
    }

    /**
     * The bootstrap/reconnect read S5's {@code GET /api/view} needs: {@code view} and {@code
     * watermark} came from the exact same {@link Committed} snapshot (one {@code current.get()}),
     * so a client that resumes the live feed from {@code watermark + 1} can never see a gap or a
     * duplicate relative to what {@code view} already shows it.
     */
    public record ViewSnapshot(PlayerView view, long watermark) {
    }

    private final Catalog catalog;
    private final Engine engine;
    private final AtomicReference<Committed> current;
    private final Journal journal;
    private final AtomicLong nextSeq;
    private final CopyOnWriteArrayList<Subscriber> subscribers = new CopyOnWriteArrayList<>();
    private final ExecutorService writer;

    public GameHost(Catalog catalog, GameState initial, Journal journal) {
        this(catalog, new EngineImpl(catalog), initial, journal);
    }

    /**
     * As the 3-arg constructor, but with an explicit {@link Engine} (test doubles) or a {@code
     * journal} that already carries history (S6's restart-recovery path: {@code
     * DurableJournal.load}'s populated journal, {@code initial} being the state that fold already
     * rebuilt). Resumes both the published watermark and the seq counter from {@code journal}
     * itself (S6 Hazard A) rather than assuming a brand-new game: {@link #resumeSeqFrom} reads the
     * journal's own last entry, so a fresh, empty {@code journal} (S1's only case until now)
     * degenerates to exactly the old hardcoded behavior — {@code watermark = 0}, {@code nextSeq =
     * 1} — and a populated one resumes past whatever it already recorded, with no double-append and
     * no seq collision/gap.
     */
    public GameHost(Catalog catalog, Engine engine, GameState initial, Journal journal) {
        this.catalog = catalog;
        this.engine = engine;
        long resumeSeq = resumeSeqFrom(journal);
        this.current = new AtomicReference<>(new Committed(initial, resumeSeq));
        this.journal = journal;
        this.nextSeq = new AtomicLong(resumeSeq + 1);
        this.writer = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "game-host-writer");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * The seq {@code journal} already reflects — its last entry's own last seq, or {@code 0} if
     * {@code journal} is empty (a brand-new game). {@code GameHost} resumes its watermark and its
     * {@code nextSeq} counter from exactly this value (S6 Hazard A: a restarted {@code GameHost}
     * must neither re-assign a seq a persisted entry already owns, nor report a watermark of
     * {@code 0} for a state that already reflects real committed history).
     */
    private static long resumeSeqFrom(Journal journal) {
        List<Journal.Entry> entries = journal.entriesFrom(0);
        if (entries.isEmpty()) {
            return 0;
        }
        Journal.Entry last = entries.get(entries.size() - 1);
        return last.firstSeq() + last.events().size() - 1;
    }

    /** The catalog the {@link Engine} was constructed with; fixed for the process's life. */
    public Catalog catalog() {
        return catalog;
    }

    /** Registers {@code subscriber} to receive fan-out deliveries for every future committed batch. */
    public void subscribe(Subscriber subscriber) {
        subscribers.add(subscriber);
    }

    public void unsubscribe(Subscriber subscriber) {
        subscribers.remove(subscriber);
    }

    /**
     * Enqueues {@code command} (submitted by {@code actor}) onto the single writer and blocks
     * until it has been decided. {@code actor} is who is acting; authorizing that {@code
     * command.player() == actor} is an S3 concern (the seam is threaded through now so it exists
     * later) — S1 does not enforce it.
     */
    public SubmitResult submit(PlayerId actor, Command command) {
        try {
            return writer.submit(() -> applyOnWriter(actor, command)).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while awaiting the game host's single writer", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("the game host's single writer failed", e.getCause());
        }
    }

    /**
     * The writer body (architecture.md §2.3), run with exactly one in flight at a time by
     * construction (the single-threaded executor). Refused commands return without touching
     * {@link #current}, {@link #nextSeq}, or {@link #journal} at all.
     */
    private SubmitResult applyOnWriter(PlayerId actor, Command command) {
        GameState state = current.get().state();
        ReduceResult result = engine.reduce(state, command);
        return switch (result) {
            case ReduceResult.Refused refused -> new Refused(refused.rejection());
            case ReduceResult.Reduced reduced -> {
                List<Event> events = reduced.events();
                long firstSeq = nextSeq.getAndAdd(events.size());
                journal.append(firstSeq, command, events);
                long lastSeq = firstSeq + events.size() - 1;
                current.set(new Committed(reduced.state(), lastSeq));
                List<RedactedEvent> callerEvents = fanOut(firstSeq, events, actor);
                yield new Accepted(firstSeq, callerEvents);
            }
        };
    }

    /**
     * The only place a raw {@link Event} becomes a {@link RedactedEvent} (architecture.md §5.2):
     * for each event in the batch (already assigned its global seq), redact it once per registered
     * subscriber's own viewpoint and enqueue the delivery, and separately redact it for {@code
     * actor} to build the caller's own return value — the same redaction {@code actor} would get
     * if it also happened to be subscribed, computed once and reused when it is.
     */
    private List<RedactedEvent> fanOut(long firstSeq, List<Event> events, PlayerId actor) {
        List<RedactedEvent> callerEvents = new ArrayList<>(events.size());
        for (int i = 0; i < events.size(); i++) {
            Event event = events.get(i);
            long seq = firstSeq + i;
            RedactedEvent forActor = EventRedactor.redact(event, actor);
            callerEvents.add(forActor);
            for (Subscriber subscriber : subscribers) {
                RedactedEvent redacted = subscriber.viewer().equals(actor)
                        ? forActor
                        : EventRedactor.redact(event, subscriber.viewer());
                subscriber.deliver(seq, redacted);
            }
        }
        return callerEvents;
    }

    // -- reads: lock-free, never on the writer thread --

    /** A redacted bootstrap/reconnect snapshot for {@code player} (architecture.md §6). */
    public PlayerView viewFor(PlayerId player) {
        return engine.viewFor(current.get().state(), player);
    }

    /** What {@code player} may legally do right now; a straight passthrough of {@code Engine.legalCommands}. */
    public List<Command> legalCommands(PlayerId player) {
        return engine.legalCommands(current.get().state(), player);
    }

    /** Round/phase/current-player, derived purely from {@code flow.stack()} (architecture.md §8). */
    public GameStatus status() {
        return GameStatus.of(current.get().state());
    }

    /**
     * The raw current {@code GameState} snapshot. Not part of the redaction boundary (nothing here
     * ever serializes it to a client uncontrolled — architecture.md §4.1's "redact before
     * serialize, always" still holds for every real endpoint); exposed for journal-replay proofs,
     * admin/debug tooling, and tests.
     */
    public GameState currentState() {
        return current.get().state();
    }

    /**
     * The highest journal {@code seq} reflected in the currently published state (S5 Hazard A) —
     * {@code 0} before any command has ever been accepted. A live SSE reconnect (S5's {@code
     * subscribe-then-backfill}) reads this <em>after</em> registering its {@link Subscriber} so
     * every event with {@code seq > watermark()} at that point is guaranteed to still arrive on
     * the live feed (see {@code stream.SseChannel}'s own note on why that ordering is safe).
     */
    public long watermark() {
        return current.get().lastSeq();
    }

    /**
     * The bootstrap/reconnect read (S5 Hazard A): {@code player}'s redacted {@link PlayerView} and
     * the {@code seq} watermark it was computed from, read from one {@code current.get()} so the
     * two can never disagree — the atomicity {@code GET /api/view} depends on to hand a client a
     * resume point that is neither a gap nor a duplicate relative to what the view already shows.
     */
    public ViewSnapshot viewWithWatermark(PlayerId player) {
        Committed committed = current.get();
        return new ViewSnapshot(engine.viewFor(committed.state(), player), committed.lastSeq());
    }

    public Journal journal() {
        return journal;
    }

    @Override
    public void close() {
        writer.shutdown();
        try {
            if (!writer.awaitTermination(5, TimeUnit.SECONDS)) {
                writer.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            writer.shutdownNow();
        }
    }
}
