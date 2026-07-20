package scboardgame.server.host;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import engine.Engine;
import engine.ReduceResult;
import engine.command.Command;
import engine.event.Event;
import engine.state.GameState;
import engine.state.PlayerId;
import engine.state.Ruleset;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.pcollections.TreePVector;
import scboardgame.server.codec.CommandCodec;
import scboardgame.server.codec.OutboundJson;
import scboardgame.server.codec.RulesetCodec;

/**
 * S6's durable, file-backed {@link Journal}: an append-only file — one header line, then one
 * framed record per committed {@code (seq, Command)} — plus the same in-memory {@link Entry} list
 * {@link InMemoryJournal} already keeps (S5's SSE backfill reads {@link #entriesFrom(long)}
 * regardless of which {@code Journal} implementation is behind {@code GameHost}, so a durable
 * implementation still has to serve it from memory, not from disk, on every read).
 *
 * <h2>The durable source of truth is {@code {players, ruleset, seed}} — never a serialized fixture</h2>
 *
 * The file's header carries exactly the three numbers {@code GameState.newGame} needs (architecture.md
 * §7's "the initial state is itself now just three numbers"), <b>not</b> a serialized {@code
 * GameState}. A serialized snapshot freezes a {@code serialVersionUID} and Setup's RNG outcomes at
 * whatever the engine happened to produce the day it was written; folding {@code newGame(seed) +
 * every logged command} through {@code Engine.reduce} instead survives an engine bug-fix (the fixed
 * reducer re-derives the corrected history) and never bakes anything in. <b>Do not "optimize" this
 * back into seeding from a serialized fixture</b> — that would silently reintroduce exactly the
 * staleness hazard this class exists to avoid. A {@link GameSnapshot} is the <em>only</em> place a
 * serialized {@code GameState} is allowed to appear at all, and even then only as an optional,
 * clearly-labeled fold-<em>shortcut</em> cache (see {@link #load(Path, Engine)}'s snapshot overload).
 *
 * <h2>File format</h2>
 *
 * JSONL (one JSON object per line) — a deliberately simple framing, not a custom binary one:
 * <pre>
 * {"apiVersion":1,"players":["player1","player2"],"ruleset":{"broodWar":false,"variants":[]},"seed":777}
 * {"firstSeq":1,"eventCount":1,"command":{"@type":"ChooseFaction", ...}}
 * {"firstSeq":2,"eventCount":3,"command":{"@type":"PlaceOrder", ...}}
 * </pre>
 * The command is encoded via S2's {@link CommandCodec} — the one place a {@code Command} variant
 * is enumerated, reused rather than re-derived here. Deliberately <b>not</b> storing each entry's
 * {@link Event}s: they are always re-derived by replaying the command through {@code Engine.reduce}
 * on load, which is both simpler (one canonical framing for state <em>and</em> history) and exactly
 * what "the journal re-folds through the reducer regardless" (Hazard B) means in code — trusting a
 * stored event a past process happened to compute would be exactly the staleness risk the seed
 * record above avoids for state. {@code eventCount} is stored purely so a {@link GameSnapshot}
 * fold-shortcut (which skips replaying the prefix, so never learns those events at all) can still
 * locate the entry boundary the snapshot's watermark refers to without running {@code reduce}.
 *
 * <h2>Durability</h2>
 *
 * {@link #append(long, Command, List)} writes its line and calls {@code fsync} ({@link
 * java.io.FileDescriptor#sync()}) before returning — the commit only reaches the caller once the
 * bytes are durable, so a crash immediately after a successful {@code append} loses nothing.
 *
 * <h2>Fold-on-load, no double-append (Hazard A)</h2>
 *
 * {@link #load(Path, Engine)} is a static factory, not a constructor a live {@code GameHost} drives:
 * it opens the file for <em>reading</em> first, folds {@code newGame(seed)} through every recorded
 * command via {@code engine.reduce} (never {@code GameHost.submit}, so nothing here ever re-enters
 * the single-writer pipeline or re-appends what's already on disk), collects the replayed {@link
 * Entry} list, and only <em>then</em> opens the file for appending. The returned {@link Loaded}
 * bundles the rebuilt {@code GameState}, the now-populated {@code DurableJournal} (whose {@link
 * #append} will only ever write <em>new</em> lines, after everything already on disk), and the
 * {@code seq} to resume from — which {@code GameHost}'s own constructor now derives from the
 * journal's own last entry (see {@code GameHost}'s {@code resumeSeqFrom}), so passing a populated
 * journal to a fresh {@code GameHost} does not restart its counter at 1.
 */
public final class DurableJournal implements Journal {

    private static final int FILE_API_VERSION = 1;

    private static final String API_VERSION_KEY = "apiVersion";
    private static final String PLAYERS_KEY = "players";
    private static final String RULESET_KEY = "ruleset";
    private static final String SEED_KEY = "seed";
    private static final String FIRST_SEQ_KEY = "firstSeq";
    private static final String EVENT_COUNT_KEY = "eventCount";
    private static final String COMMAND_KEY = "command";

    private final Seed seed;
    private final Path file;
    private final CopyOnWriteArrayList<Entry> entries;
    private final FileOutputStream out;

    private DurableJournal(Seed seed, Path file, List<Entry> initialEntries, FileOutputStream out) {
        this.seed = seed;
        this.file = file;
        this.entries = new CopyOnWriteArrayList<>(initialEntries);
        this.out = out;
    }

    /**
     * Creates a brand-new durable journal file at {@code file} (must not already exist — this is
     * the fresh-provisioning path, not a resume), writing its header line immediately.
     */
    public static DurableJournal create(Path file, Seed seed) {
        if (Files.exists(file)) {
            throw new IllegalStateException(
                    "refusing to create a durable journal over an existing file: " + file
                            + " — use DurableJournal.load to resume it instead");
        }
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            FileOutputStream out = new FileOutputStream(file.toFile(), true);
            DurableJournal journal = new DurableJournal(seed, file, List.of(), out);
            journal.writeLineAndFsync(headerLine(seed));
            return journal;
        } catch (IOException e) {
            throw new UncheckedIOException("failed to create durable journal at " + file, e);
        }
    }

    /** The fold-on-load result (Hazard A): see this class's own top-level note. */
    public record Loaded(GameState current, DurableJournal journal, long nextSeq) {
    }

    /**
     * Folds {@code file}'s header + every recorded command through {@code engine.reduce}, from
     * scratch — the always-correct default (no snapshot shortcut). See the 3-arg overload for the
     * snapshot fold-shortcut (Hazard B).
     */
    public static Loaded load(Path file, Engine engine) {
        return load(file, Optional.empty(), engine);
    }

    /**
     * As {@link #load(Path, Engine)}, but given an optional {@link GameSnapshot}: if present and
     * its {@code watermark} lines up exactly with a real entry boundary in {@code file} (the
     * snapshot's own bookkeeping, not a guess), the fold starts from {@code snapshot.state()} and
     * replays only the journal <em>tail</em> after the watermark — the fold-shortcut (Hazard B). If
     * the snapshot is absent, unreadable, or its watermark doesn't correspond to any real boundary
     * (a corrupt or mismatched cache), this transparently falls back to the always-correct full
     * fold from scratch — a snapshot can only ever save work, never change the answer, and never
     * fails the load.
     *
     * <p><b>Known scope limitation:</b> when the shortcut is taken, entries at or before the
     * snapshot's watermark are <em>not</em> reconstructed in the returned journal's in-memory {@link
     * #entriesFrom(long)} list (that would require replaying them anyway, defeating the shortcut).
     * A reconnecting SSE client whose {@code Last-Event-ID} predates the watermark falls outside
     * what this process can backfill and must re-bootstrap via {@code GET /api/view} — the same
     * policy {@code stream.SseChannel}'s retention window already applies for a client that's simply
     * too far behind.
     */
    public static Loaded load(Path file, Optional<GameSnapshot> snapshot, Engine engine) {
        List<String> lines = readLines(file);
        if (lines.isEmpty()) {
            throw new IllegalStateException("durable journal file has no header: " + file);
        }
        Seed seed = decodeHeader(parseJson(lines.get(0)));
        List<RawRecord> records = new ArrayList<>();
        for (int i = 1; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank()) {
                continue;
            }
            records.add(decodeRecord(parseJson(line)));
        }

        Fold fold = snapshot.flatMap(s -> tryShortcut(s, records, engine))
                .orElseGet(() -> fullFold(seed, records, engine));

        try {
            FileOutputStream out = new FileOutputStream(file.toFile(), true);
            DurableJournal journal = new DurableJournal(seed, file, fold.entries(), out);
            return new Loaded(fold.state(), journal, fold.nextSeq());
        } catch (IOException e) {
            throw new UncheckedIOException("failed to open durable journal for append: " + file, e);
        }
    }

    @Override
    public Seed seed() {
        return seed;
    }

    /**
     * Writes {@code command}'s line and fsyncs before recording {@code events} in memory — only
     * ever called from {@code GameHost}'s single writer (the {@link Journal} interface's own
     * contract), so no additional locking is needed here, exactly as {@link InMemoryJournal}
     * already assumes for its own append.
     */
    @Override
    public void append(long firstSeq, Command command, List<Event> events) {
        ObjectNode record = OutboundJson.mapper().createObjectNode();
        record.put(FIRST_SEQ_KEY, firstSeq);
        record.put(EVENT_COUNT_KEY, events.size());
        record.set(COMMAND_KEY, CommandCodec.encode(command));
        writeLineAndFsync(record.toString());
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

    /** The file this journal is durably backed by (tests/ops introspection; not part of {@link Journal}). */
    public Path file() {
        return file;
    }

    private void writeLineAndFsync(String line) {
        try {
            byte[] bytes = (line + System.lineSeparator()).getBytes(StandardCharsets.UTF_8);
            out.write(bytes);
            out.flush();
            out.getFD().sync();
        } catch (IOException e) {
            throw new UncheckedIOException("failed to durably append to journal file " + file, e);
        }
    }

    // -- header / record wire shape --

    private static String headerLine(Seed seed) {
        ObjectNode header = OutboundJson.mapper().createObjectNode();
        header.put(API_VERSION_KEY, FILE_API_VERSION);
        ArrayNode players = header.putArray(PLAYERS_KEY);
        for (PlayerId player : seed.players()) {
            players.add(player.leader());
        }
        header.set(RULESET_KEY, RulesetCodec.encode(seed.ruleset()));
        header.put(SEED_KEY, seed.seed());
        return header.toString();
    }

    private static Seed decodeHeader(JsonNode header) {
        List<PlayerId> players = new ArrayList<>();
        for (JsonNode playerNode : requireArray(header, PLAYERS_KEY)) {
            players.add(new PlayerId(playerNode.asText()));
        }
        Ruleset ruleset = RulesetCodec.decode(header.get(RULESET_KEY));
        long seedValue = requireLong(header, SEED_KEY);
        return new Seed(TreePVector.from(players), ruleset, seedValue);
    }

    /** One decoded-but-not-yet-reduced file record: the command and the seq range it once occupied. */
    private record RawRecord(long firstSeq, int eventCount, Command command) {
        long lastSeq() {
            return firstSeq + eventCount - 1;
        }
    }

    private static RawRecord decodeRecord(JsonNode node) {
        long firstSeq = requireLong(node, FIRST_SEQ_KEY);
        int eventCount = node.get(EVENT_COUNT_KEY).asInt();
        Command command = CommandCodec.decode(node.get(COMMAND_KEY));
        return new RawRecord(firstSeq, eventCount, command);
    }

    private static JsonNode parseJson(String line) {
        try {
            return OutboundJson.mapper().readTree(line);
        } catch (IOException e) {
            throw new UncheckedIOException("malformed durable journal line: " + line, e);
        }
    }

    private static List<String> readLines(Path file) {
        try {
            return Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("failed to read durable journal file " + file, e);
        }
    }

    private static JsonNode requireArray(JsonNode node, String key) {
        JsonNode value = node.get(key);
        if (value == null || !value.isArray()) {
            throw new IllegalStateException("durable journal header missing array \"" + key + "\"");
        }
        return value;
    }

    private static long requireLong(JsonNode node, String key) {
        JsonNode value = node.get(key);
        if (value == null || !value.isIntegralNumber()) {
            throw new IllegalStateException("durable journal record missing integer \"" + key + "\"");
        }
        return value.asLong();
    }

    // -- folding (Hazard A: no double-append, replay never re-enters GameHost.submit) --

    /** The outcome of folding some prefix/all of {@code records} through {@code Engine.reduce}. */
    private record Fold(GameState state, List<Entry> entries, long nextSeq) {
    }

    private static Fold fullFold(Seed seed, List<RawRecord> records, Engine engine) {
        GameState state = GameState.newGame(seed.players(), seed.ruleset(), seed.seed());
        List<Entry> entries = new ArrayList<>();
        long nextSeq = 1;
        for (RawRecord record : records) {
            ReduceResult result = engine.reduce(state, record.command());
            if (!(result instanceof ReduceResult.Reduced reduced)) {
                throw new IllegalStateException(
                        "durable journal replay failed at firstSeq " + record.firstSeq() + ": "
                                + record.command() + " was refused by the current reducer (" + result + ")");
            }
            entries.add(new Entry(record.firstSeq(), record.command(), reduced.events()));
            state = reduced.state();
            nextSeq = record.firstSeq() + reduced.events().size();
        }
        return new Fold(state, entries, nextSeq);
    }

    /**
     * The Hazard B fold-shortcut: valid only if {@code snapshot.watermark()} is exactly the last
     * seq of some prefix of {@code records} (a real entry boundary, including the "before anything"
     * boundary at {@code watermark == 0}). Folds only the tail after that boundary, starting from
     * {@code snapshot.state()} instead of {@code newGame(seed)} — the whole point of the shortcut is
     * skipping re-deriving that prefix, so the tail is still genuinely replayed through {@code
     * engine.reduce} (Hazard B's "the journal re-folds through the reducer regardless" — a snapshot
     * only changes <em>where the fold starts</em>, never that everything after it is re-derived
     * fresh). Returns empty (never throws) if the watermark doesn't align with any real boundary —
     * the caller then falls back to {@link #fullFold}, the always-correct default.
     */
    private static Optional<Fold> tryShortcut(GameSnapshot snapshot, List<RawRecord> records, Engine engine) {
        int splitIndex;
        if (snapshot.watermark() == 0) {
            splitIndex = 0;
        } else {
            splitIndex = -1;
            for (int i = 0; i < records.size(); i++) {
                if (records.get(i).lastSeq() == snapshot.watermark()) {
                    splitIndex = i + 1;
                    break;
                }
            }
            if (splitIndex < 0) {
                return Optional.empty();
            }
        }

        GameState state = snapshot.state();
        List<Entry> entries = new ArrayList<>();
        long nextSeq = snapshot.watermark() + 1;
        for (int i = splitIndex; i < records.size(); i++) {
            RawRecord record = records.get(i);
            ReduceResult result = engine.reduce(state, record.command());
            if (!(result instanceof ReduceResult.Reduced reduced)) {
                throw new IllegalStateException(
                        "durable journal replay failed at firstSeq " + record.firstSeq() + ": "
                                + record.command() + " was refused by the current reducer (" + result + ")");
            }
            entries.add(new Entry(record.firstSeq(), record.command(), reduced.events()));
            state = reduced.state();
            nextSeq = record.firstSeq() + reduced.events().size();
        }
        return Optional.of(new Fold(state, entries, nextSeq));
    }
}
