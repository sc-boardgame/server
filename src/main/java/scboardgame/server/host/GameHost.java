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
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import scboardgame.server.chat.ChatMessage;
import scboardgame.server.clock.ClockSnapshot;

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
    public sealed interface SubmitResult permits Accepted, Refused, Unavailable {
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
     * The command was legal and reduced cleanly, but could not be made <b>durable</b>
     * (persistence/plan.md P2 task 7) — so it was not committed at all. Like {@link Refused}, this
     * leaves {@link #current}, {@link #nextSeq} and the journal exactly as they were, and nothing
     * was fanned out; unlike {@link Refused} it says nothing whatsoever about the command's
     * legality, and <b>the caller may safely retry the identical command</b>.
     *
     * <p>Keeping this distinct from {@code Refused} is the whole point: collapsing them would tell
     * a client its perfectly legal move was against the rules, which is both false and unactionable.
     * {@code http.CommandHandler} maps this to <b>503</b> (transient — retry) or <b>409</b> when
     * {@code fenced}, never to {@code Refused}'s 422.
     *
     * @param reason  a human-readable diagnosis for logs and the error body — never the raw stack
     * @param fenced  {@code true} if another writer owns this game (plan.md §4 hurdle 3): fatal and
     *                non-retryable, and this process must stop serving the game. {@code false} for a
     *                transient failure the very next command may well survive.
     */
    public record Unavailable(String reason, boolean fenced) implements SubmitResult {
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
     *
     * <p>Public only because it is what {@link #onCommit} hands a listener (P2 task 8); nothing
     * outside {@code GameHost} ever constructs one.
     */
    public record Committed(GameState state, long lastSeq) {
    }

    /**
     * The bootstrap/reconnect read S5's {@code GET /api/view} needs: {@code view} and {@code
     * watermark} came from the exact same {@link Committed} snapshot (one {@code current.get()}),
     * so a client that resumes the live feed from {@code watermark + 1} can never see a gap or a
     * duplicate relative to what {@code view} already shows it.
     */
    public record ViewSnapshot(PlayerView view, long watermark) {
    }

    private static final Logger LOG = LoggerFactory.getLogger(GameHost.class);

    private final Catalog catalog;
    private final Engine engine;
    private final AtomicReference<Committed> current;
    private final Journal journal;
    private final AtomicLong nextSeq;
    private final CopyOnWriteArrayList<Subscriber> subscribers = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<Consumer<Committed>> commitListeners = new CopyOnWriteArrayList<>();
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

    /** Hands a chat message to every subscriber. It touches neither the state nor the journal. */
    public void say(ChatMessage message) {
        subscribers.forEach(subscriber -> subscriber.hear(message));
    }

    /** Hands the game's clocks to every subscriber. They are no part of the game either. */
    public void show(ClockSnapshot clocks) {
        subscribers.forEach(subscriber -> subscriber.show(clocks));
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
            // A durability failure is an expected outcome with a network-backed journal, not a bug:
            // surface it as a typed SubmitResult so the HTTP layer can say "retry" (503/409) rather
            // than the "something broke" 500 an IllegalStateException produces (P2 task 7). Any
            // *other* writer failure still is a bug, and keeps its old loud 500 treatment.
            if (e.getCause() instanceof AppendFailed appendFailed) {
                return new Unavailable(appendFailed.getMessage(), appendFailed.fenced());
            }
            throw new IllegalStateException("the game host's single writer failed", e.getCause());
        }
    }

    /**
     * The writer body (architecture.md §2.3), run with exactly one in flight at a time by
     * construction (the single-threaded executor).
     *
     * <p><b>A refused command touches NOTHING</b> — it returns without writing {@link #current},
     * {@link #nextSeq}, or {@link #journal}.
     *
     * <p><b>A failed append likewise leaves {@code current}, {@code nextSeq} and the journal exactly
     * as they were</b> (P2 task 6, plan.md §4 hurdle 1). {@code nextSeq} is necessarily burned
     * <em>before</em> the append (the append needs to know its own {@code firstSeq} for the insert to
     * be idempotent — see {@link Journal#append}), so the failure path explicitly un-burns it. That
     * rollback is safe for one reason and one reason only: {@link Journal#append} is required to be
     * <b>definitive</b>. If an append could return "maybe committed", rolling back over its seq range
     * would hand the same seq to the next command while the first is durable — a forked total order,
     * exactly what {@code GameHostConcurrencyTest} and SSE resume both depend on never happening.
     *
     * <p><b>That obligation sits squarely on the {@code Journal} implementation, and it is not free
     * to satisfy.</b> {@code persistence.PostgresJournal} carries a disambiguation query and an
     * early-return path specifically to uphold it — an earlier version of that class had a hole where
     * a batch that had genuinely committed could still make {@code append} throw (a lease revoked
     * between the commit and its lost acknowledgement), which would have made this rollback run over
     * a durable range and falsify the paragraph above. It was found in review and closed; see that
     * class's {@code append} javadoc for the full interleaving. The point for a future reader here:
     * this rollback is only as sound as the weakest {@code Journal.append} in the codebase, so if you
     * are writing a new backend, that contract is the thing to get right.
     */
    private SubmitResult applyOnWriter(PlayerId actor, Command command) {
        GameState state = current.get().state();
        ReduceResult result = engine.reduce(state, command);
        return switch (result) {
            case ReduceResult.Refused refused -> new Refused(refused.rejection());
            case ReduceResult.Reduced reduced -> {
                List<Event> events = reduced.events();
                long firstSeq = nextSeq.getAndAdd(events.size());
                try {
                    journal.append(firstSeq, command, events);
                } catch (RuntimeException e) {
                    // Safe to un-burn: we are on the single writer thread, `current` has not been
                    // published, and fanOut has not run — nothing outside this frame has observed
                    // this seq range. `append` is required to be definitive (committed or not), so
                    // there is no case where the range is durable and we roll back over it.
                    nextSeq.addAndGet(-events.size());
                    throw AppendFailed.of(firstSeq, command, e);
                }
                long lastSeq = firstSeq + events.size() - 1;
                Committed committed = new Committed(reduced.state(), lastSeq);
                current.set(committed);
                List<RedactedEvent> callerEvents = fanOut(firstSeq, events, actor);
                notifyCommitListeners(committed);
                yield new Accepted(firstSeq, callerEvents);
            }
        };
    }

    /**
     * The writer-internal signal that {@link Journal#append} failed definitively, carrying the
     * fenced/transient classification {@link #submit} needs to build an {@link Unavailable}. Private
     * so a durability failure can never be confused with an arbitrary bug escaping the writer, which
     * must keep failing loudly as a 500.
     */
    private static final class AppendFailed extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final transient boolean fenced;

        private AppendFailed(String message, boolean fenced, Throwable cause) {
            super(message, cause);
            this.fenced = fenced;
        }

        boolean fenced() {
            return fenced;
        }

        static AppendFailed of(long firstSeq, Command command, RuntimeException cause) {
            // Journal.Fenced is a bare marker declared in `host` precisely so this classification
            // needs no import of `persistence` (see Journal.Fenced's own note).
            boolean fenced = cause instanceof Journal.Fenced;
            String what = fenced
                    ? "another writer owns this game — this process must stop serving it"
                    : "the journal could not durably record this command";
            return new AppendFailed(
                    what + " (at seq " + firstSeq + ", " + command.getClass().getSimpleName() + "): "
                            + cause.getMessage(),
                    fenced, cause);
        }
    }

    // -- commit listeners (P2 task 8) --

    /**
     * Registers {@code listener} to be invoked <b>on the writer thread, after each commit</b>, with
     * the state that commit published. The seam exists so bookkeeping that must react to committed
     * state — P2's completion detection, which stamps {@code status = 'COMPLETED'} on the {@code
     * game} row when the flow stack reaches {@code Frame.GameOverFrame} — can live in {@code
     * persistence} without {@code host} ever importing it (plan.md §6 decision 6; the ArchUnit JDBC
     * confinement rule would fail the build otherwise).
     *
     * <p><b>Contract for a listener:</b> it must not block (it runs on the single writer, so a slow
     * listener stalls the whole game) and must not throw. A listener that throws anyway is caught and
     * logged rather than propagated — <b>bookkeeping must never take down a game that has already
     * committed</b>. By the time a listener runs, the commit is durable, {@code current} is
     * published, and fan-out has already been enqueued, so there is nothing left to roll back and
     * failing the {@code submit} at that point would report a false negative to the caller.
     */
    public void onCommit(Consumer<Committed> listener) {
        commitListeners.add(listener);
    }

    private void notifyCommitListeners(Committed committed) {
        for (Consumer<Committed> listener : commitListeners) {
            try {
                listener.accept(committed);
            } catch (RuntimeException e) {
                LOG.error("a commit listener failed at seq {} — the commit itself stands, "
                        + "since it was already durable and published before the listener ran",
                        committed.lastSeq(), e);
            }
        }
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

    /** Whose decisions {@code seat} makes right now, its own but for {@code Engine.actingAs}'s one exception. */
    public PlayerId actingAs(PlayerId seat) {
        return engine.actingAs(current.get().state(), seat);
    }

    /** A redacted bootstrap/reconnect snapshot for {@code seat} (architecture.md §6). */
    public PlayerView viewFor(PlayerId seat) {
        return viewOf(current.get().state(), seat);
    }

    private PlayerView viewOf(GameState state, PlayerId seat) {
        return engine.viewFor(state, engine.actingAs(state, seat));
    }

    /** What {@code seat} may legally do right now, straight from {@code Engine.legalCommands}. */
    public List<Command> legalCommands(PlayerId seat) {
        GameState state = current.get().state();
        return engine.legalCommands(state, engine.actingAs(state, seat));
    }

    /** Round/phase/current-player, derived purely from {@code flow.stack()} (architecture.md §8). */
    public GameStatus status() {
        GameState state = current.get().state();
        GameStatus status = GameStatus.of(state);
        // Everybody waits for the seat that decides, not for the player it decides for.
        return new GameStatus(status.round(), status.phase(), status.currentPlayer().map(player ->
                state.flow().turnOrder().stream()
                        .filter(seat -> engine.actingAs(state, seat).equals(player)).findFirst().orElse(player)));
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
        return new ViewSnapshot(viewOf(committed.state(), player), committed.lastSeq());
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
