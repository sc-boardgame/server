package scboardgame.server.host;

import engine.Engine;
import engine.ReduceResult;
import engine.command.Command;
import engine.state.GameState;
import java.util.ArrayList;
import java.util.List;

/**
 * The one canonical from-scratch replay loop (persistence/plan.md P2 task 2): fold {@code
 * GameState.newGame(seed)} through every recorded command via {@code Engine.reduce}, in order.
 * Extracted out of {@link DurableJournal#load} so the file-backed and PostgreSQL-backed journals
 * share it verbatim rather than each carrying its own copy — <b>two divergent fold implementations
 * is the single most dangerous outcome available in this area</b>: a game written by one backend and
 * replayed by the other would silently rebuild a different {@code GameState}, and nothing downstream
 * would notice until a client saw an impossible board.
 *
 * <h2>Why this lives in {@code host/} and not {@code persistence/}</h2>
 * {@code persistence} already depends on {@code host} (it implements {@link Journal} and returns
 * {@link Journal.Entry} values). Putting the shared fold in {@code persistence} would invert that
 * into a package cycle, and would also drag the replay loop out from under the {@code host} package
 * that owns the single-writer contract it is careful not to re-enter.
 *
 * <h2>Two properties preserved verbatim from {@code DurableJournal}, and why each matters</h2>
 * <ol>
 *   <li><b>Replay calls {@code engine.reduce} directly — never {@code GameHost.submit}</b> (S6
 *       Hazard A). Routing replay through the live pipeline would re-enter the single writer and
 *       re-append every replayed command to the very journal being read, doubling the history on
 *       each restart. The fold is deliberately a pure function of {@code (seed, records, engine)}
 *       with no journal, no host, and no side effect of any kind.</li>
 *   <li><b>A command refused by the <em>current</em> reducer throws</b>, naming the offending
 *       {@code firstSeq} and the command itself. This is the load-bearing signal that an engine
 *       change has made an archived journal unfoldable (plan.md §2's whole rationale for storing
 *       events alongside commands); silently skipping the record would rebuild a plausible-looking
 *       state that never actually happened.</li>
 * </ol>
 *
 * <p>{@code DurableJournal} keeps its own {@link GameSnapshot} fold-<em>shortcut</em> locally —
 * only the always-correct from-scratch fold is shared, since the shortcut is inherently tied to the
 * file backend's own snapshot-cache bookkeeping.
 */
public final class JournalFold {

    private JournalFold() {
    }

    /**
     * One decoded-but-not-yet-reduced journal record: the command, and the seq range it occupied
     * when it was originally committed. {@code eventCount} is carried rather than re-derived
     * because a caller may need to locate entry boundaries without running {@code reduce} at all
     * (see {@code DurableJournal}'s snapshot shortcut), and because it is what the storage layer
     * actually recorded — an authoritative record of what the reducer emitted at write time.
     */
    public record Record(long firstSeq, int eventCount, Command command) {

        /** The last seq this record occupied: {@code firstSeq + eventCount - 1}. */
        public long lastSeq() {
            return firstSeq + eventCount - 1;
        }
    }

    /**
     * The outcome of a fold: the rebuilt state, the replayed {@link Journal.Entry} list (with the
     * events the <em>current</em> reducer emitted, not the ones that were stored), and the seq the
     * next command should be assigned.
     */
    public record Result(GameState state, List<Journal.Entry> entries, long nextSeq) {
    }

    /**
     * Folds {@code GameState.newGame(seed)} through every record in {@code records}, in order, via
     * {@code engine.reduce}. {@code nextSeq} is {@code 1} for an empty {@code records} (a
     * brand-new game), else one past the last record's own last seq.
     *
     * @throws IllegalStateException if the current reducer refuses a recorded command — the
     *         message names the record's {@code firstSeq} and the command, so an engine change that
     *         has made an archived journal unfoldable is immediately diagnosable
     */
    public static Result fromScratch(Journal.Seed seed, List<Record> records, Engine engine) {
        GameState state = GameState.newGame(seed.players(), seed.ruleset(), seed.seed());
        return foldOnto(state, 1, records, 0, engine);
    }

    /**
     * The shared replay loop both {@link #fromScratch} and {@code DurableJournal}'s snapshot
     * shortcut run: fold {@code records} from index {@code fromIndex} onto {@code state}, starting
     * from {@code nextSeq} if nothing is replayed at all.
     *
     * <p>Package-private on purpose: the only legitimate caller of the partial form is {@code
     * DurableJournal}'s shortcut, whose validity depends on its own watermark/boundary check having
     * already run. Exposing "fold onto an arbitrary state" publicly would invite exactly the
     * fold-from-a-serialized-fixture shortcut {@code DurableJournal}'s class javadoc warns against.
     */
    static Result foldOnto(GameState state, long nextSeq, List<Record> records, int fromIndex, Engine engine) {
        GameState folded = state;
        List<Journal.Entry> entries = new ArrayList<>();
        long seq = nextSeq;
        for (int i = fromIndex; i < records.size(); i++) {
            Record record = records.get(i);
            ReduceResult result = engine.reduce(folded, record.command());
            if (!(result instanceof ReduceResult.Reduced reduced)) {
                throw new IllegalStateException(
                        // Wording note: DurableJournal's two now-deleted copies of this loop said
                        // "durable journal replay failed". The fold is shared with a database-backed
                        // journal now, where "durable journal" would point a reader at the wrong
                        // backend entirely, so the message is backend-neutral. The load-bearing
                        // parts — the firstSeq and the command — are unchanged, and nothing asserts
                        // the literal string (verified by grep across src/ and docs/).
                        "journal replay failed at firstSeq " + record.firstSeq() + ": "
                                + record.command() + " was refused by the current reducer (" + result + ")");
            }
            entries.add(new Journal.Entry(record.firstSeq(), record.command(), reduced.events()));
            folded = reduced.state();
            seq = record.firstSeq() + reduced.events().size();
        }
        return new Result(folded, entries, seq);
    }
}
