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
 * an immutable snapshot) and computes against it on the calling thread, so a reader can never
 * observe a torn state — at worst a slightly stale-but-consistent one.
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

    private final Catalog catalog;
    private final Engine engine;
    private final AtomicReference<GameState> current;
    private final Journal journal;
    private final AtomicLong nextSeq;
    private final CopyOnWriteArrayList<Subscriber> subscribers = new CopyOnWriteArrayList<>();
    private final ExecutorService writer;

    public GameHost(Catalog catalog, GameState initial, Journal journal) {
        this(catalog, new EngineImpl(catalog), initial, journal);
    }

    public GameHost(Catalog catalog, Engine engine, GameState initial, Journal journal) {
        this.catalog = catalog;
        this.engine = engine;
        this.current = new AtomicReference<>(initial);
        this.journal = journal;
        this.nextSeq = new AtomicLong(1);
        this.writer = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "game-host-writer");
            thread.setDaemon(true);
            return thread;
        });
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
        GameState state = current.get();
        ReduceResult result = engine.reduce(state, command);
        return switch (result) {
            case ReduceResult.Refused refused -> new Refused(refused.rejection());
            case ReduceResult.Reduced reduced -> {
                List<Event> events = reduced.events();
                long firstSeq = nextSeq.getAndAdd(events.size());
                journal.append(firstSeq, command, events);
                current.set(reduced.state());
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
        return engine.viewFor(current.get(), player);
    }

    /** What {@code player} may legally do right now; a straight passthrough of {@code Engine.legalCommands}. */
    public List<Command> legalCommands(PlayerId player) {
        return engine.legalCommands(current.get(), player);
    }

    /** Round/phase/current-player, derived purely from {@code flow.stack()} (architecture.md §8). */
    public GameStatus status() {
        return GameStatus.of(current.get());
    }

    /**
     * The raw current {@code GameState} snapshot. Not part of the redaction boundary (nothing here
     * ever serializes it to a client uncontrolled — architecture.md §4.1's "redact before
     * serialize, always" still holds for every real endpoint); exposed for journal-replay proofs,
     * admin/debug tooling, and tests.
     */
    public GameState currentState() {
        return current.get();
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
