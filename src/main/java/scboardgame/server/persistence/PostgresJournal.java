package scboardgame.server.persistence;

import com.fasterxml.jackson.databind.JsonNode;
import engine.Engine;
import engine.command.Command;
import engine.event.Event;
import engine.state.GameState;
import engine.state.PlayerId;
import engine.state.Ruleset;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.pcollections.TreePVector;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import scboardgame.server.auth.CommandActor;
import scboardgame.server.codec.CommandCodec;
import scboardgame.server.codec.OutboundJson;
import scboardgame.server.codec.RulesetCodec;
import scboardgame.server.host.Journal;
import scboardgame.server.host.JournalFold;

/**
 * The PostgreSQL-backed {@link Journal} (persistence/plan.md P2 task 3): every committed
 * {@code (command -> events)} batch written transactionally to {@code game_entry} + {@code
 * game_event}, with {@code game.last_seq} advanced in the same transaction.
 *
 * <p>Deliberately mirrors {@code host.DurableJournal}'s shape — {@link #create}/{@link #load}, and a
 * {@link Loaded} bundling {@code (state, journal, nextSeq)} — so {@code ServerMain} wires either
 * backend the same way, and so a reader who knows one knows the other. Reads ({@link
 * #entriesFrom(long)}, {@link #size()}) are served from the same in-memory {@link Entry} list
 * {@code DurableJournal} keeps: SSE backfill must not turn into a database query per reconnect, and
 * it is unchanged by this backend existing.
 *
 * <h2>{@code append} is <b>definitive</b> — the property everything else rests on</h2>
 *
 * {@code GameHost} rolls its {@code nextSeq} counter back over a failed append (P2 task 6). That is
 * only sound if a failed append <em>definitely</em> did not commit. A network failure during commit
 * is ambiguous by nature: the row may or may not be there. So this class never guesses. Statement 1
 * is written to be idempotent and epoch-fenced at once:
 *
 * <pre>
 * INSERT INTO game_entry (game_id, first_seq, event_count, actor, command, epoch)
 * SELECT ?, ?, ?, ?, ?::jsonb, ?
 * WHERE EXISTS (SELECT 1 FROM game WHERE id = ? AND epoch = ?)
 * ON CONFLICT (game_id, first_seq) DO NOTHING;
 * </pre>
 *
 * and its update count is <em>interpreted</em>, never assumed:
 *
 * <ul>
 *   <li><b>1 row</b> — committed. Proceed to the events and the progress marker.
 *   <li><b>0 rows</b> — ambiguous <em>by construction</em>: the {@code WHERE EXISTS} may have failed
 *       (our lease is gone) or the {@code ON CONFLICT} may have fired (a previous attempt of ours
 *       already committed, or a different writer owns this seq). These have opposite correct
 *       responses, so {@link #disambiguate} runs one follow-up query and resolves it to a
 *       <em>definitive</em> answer before returning or throwing.
 * </ul>
 *
 * <p>Retrying is safe — and only safe — because of that idempotency, which is exactly the
 * precondition {@code SqlErrors.withRetries}' own javadoc documents. Wrapping a non-idempotent
 * append in retries would double-append on the first network blip.
 *
 * <h2>Encoding happens on the writer thread, before the transaction</h2>
 *
 * {@code CommandCodec.encode} / {@code OutboundJson.encode} / {@code CommandActor.actorOf} all run
 * once, up front, so the bytes compared by {@link #disambiguate} on a retry are the identical bytes
 * the first attempt tried to write. Re-encoding inside each retry would compare a fresh encoding
 * against a stored one and, if the encoder ever became non-deterministic, silently misclassify our
 * own committed row as another writer's.
 *
 * <h2>Seqs come from {@code GameHost}, not from the database</h2>
 *
 * {@code seq = firstSeq + i}, byte for byte what {@code GameHost.fanOut} assigns to the same events
 * on the live feed. It is deliberately <em>not</em> re-derived here (no sequence, no {@code
 * max(seq)+1}): one {@code reduce} can emit several events that must occupy a contiguous run, and
 * {@code first_seq} has to be known <em>before</em> the insert for the insert to be idempotent at
 * all. {@code GameHost} assigns, the database's primary key enforces uniqueness — that combination
 * gives both properties, and an off-by-one here would silently desynchronize the permanent archive
 * from what clients actually saw.
 */
public final class PostgresJournal implements Journal {

    private static final Logger LOG = LoggerFactory.getLogger(PostgresJournal.class);

    // jsonb values are bound as plain strings with a `?::jsonb` cast rather than via pgjdbc's
    // PGobject. Same result, but it keeps the SQL self-describing and the code free of a
    // driver-specific type — which also keeps `org.postgresql..` out of this class's imports
    // entirely, so the ArchUnit confinement rule has one less thing to be load-bearing about.
    private static final String INSERT_ENTRY = """
            INSERT INTO game_entry (game_id, first_seq, event_count, actor, command, epoch)
            SELECT ?, ?, ?, ?, ?::jsonb, ?
            WHERE EXISTS (SELECT 1 FROM game WHERE id = ? AND epoch = ?)
            ON CONFLICT (game_id, first_seq) DO NOTHING
            """;

    private static final String INSERT_EVENT = """
            INSERT INTO game_event (game_id, seq, entry_first_seq, event)
            VALUES (?, ?, ?, ?::jsonb)
            ON CONFLICT (game_id, seq) DO NOTHING
            """;

    private static final String UPDATE_LAST_SEQ =
            "UPDATE game SET last_seq = ? WHERE id = ? AND epoch = ?";

    /** The 0-rows disambiguation query (P2 task 3). LEFT JOIN so the game row answers even with no entry. */
    private static final String DISAMBIGUATE = """
            SELECT e.command AS stored_command, g.epoch AS current_epoch
            FROM game g
            LEFT JOIN game_entry e ON e.game_id = g.id AND e.first_seq = ?
            WHERE g.id = ?
            """;

    /** Fallback verification for statement 2 when the driver reports {@code SUCCESS_NO_INFO}. */
    private static final String COUNT_EVENTS_IN_RANGE =
            "SELECT count(*) FROM game_event WHERE game_id = ? AND seq BETWEEN ? AND ?";

    private static final String SELECT_SEED =
            "SELECT players, ruleset, seed FROM game WHERE id = ?";

    private static final String SELECT_ENTRIES =
            "SELECT first_seq, event_count, command FROM game_entry WHERE game_id = ? ORDER BY first_seq";

    private final Database db;
    private final UUID gameId;
    private final Seed seed;
    private final int epoch;
    private final CopyOnWriteArrayList<Entry> entries;

    private PostgresJournal(Database db, UUID gameId, Seed seed, int epoch, List<Entry> initialEntries) {
        this.db = db;
        this.gameId = gameId;
        this.seed = seed;
        this.epoch = epoch;
        this.entries = new CopyOnWriteArrayList<>(initialEntries);
    }

    /** The load result, mirroring {@code DurableJournal.Loaded} so {@code ServerMain} wires both the same way. */
    public record Loaded(GameState current, PostgresJournal journal, long nextSeq) {
    }

    /**
     * Attaches to an already-provisioned {@code game} row and returns an empty journal ready to
     * append. Both the manager-provisioned path and the standalone path reach this the same way:
     * {@code GameRegistry.create} (or the manager) writes the row, {@code GameRegistry.acquire}
     * returns the {@code epoch}, and this attaches to it.
     *
     * <p><b>Deviation from P2 task 3's stated signature</b>, which reads {@code create(db, gameId,
     * seed, catalogSchemaVersion, epoch)} and is documented there as "writes the {@code game} row".
     * Task 9's own startup flow contradicts that — it routes the standalone case through {@code
     * registry.create + acquire} <em>before</em> {@code PostgresJournal.create} — so writing the row
     * here too would mean two classes owning the same {@code INSERT}, and a second one that quietly
     * skipped the {@code PROVISIONING} state and the epoch bump the fencing scheme depends on. Row
     * creation lives in {@link GameRegistry#create} alone; {@code catalogSchemaVersion} therefore
     * has nothing to do here and is gone from this signature.
     */
    public static PostgresJournal create(Database db, UUID gameId, Seed seed, int epoch) {
        return new PostgresJournal(db, gameId, seed, epoch, List.of());
    }

    /**
     * The resume path: reads the seed record from the {@code game} row, folds every {@code
     * game_entry} row through {@code engine.reduce} via the shared {@link JournalFold}, and returns
     * the rebuilt state alongside a journal positioned to append after it.
     *
     * <p><b>Only commands are folded</b> — never the stored events (plan.md §6 decision 1). The
     * {@code game_event} rows are an archival record of what actually happened, deliberately not an
     * input to reconstruction: trusting them would freeze a past process's computation the same way
     * seeding from a serialized {@code GameState} would, which is precisely the staleness hazard the
     * seed record exists to avoid. This uses the very same {@link JournalFold#fromScratch} loop
     * {@code DurableJournal} does, so the two backends cannot rebuild different states from the same
     * history.
     *
     * <p><b>The seed and the command log are read in two independent transactions</b>, so they are
     * not a consistent snapshot of each other. That is safe only because of a precondition on the
     * caller: {@code load} must be called <em>after</em> {@code GameRegistry.acquire} has returned a
     * fresh lease, which bumped the epoch and thereby fenced out any previous writer. With no writer
     * able to append, nothing can change between the two reads. <b>Do not call this without holding
     * a current lease</b> — and if a future caller ever needs to, the two reads must be folded into
     * one transaction first. (The seed itself is immutable once written, so the exposure is entirely
     * on the command log.)
     *
     * @throws IllegalStateException if {@code gameId} has no {@code game} row, or if the current
     *         reducer refuses a recorded command, or if a recorded command's stored
     *         {@code event_count} disagrees with what today's reducer emits (the fold names the
     *         offending {@code first_seq} in each case)
     */
    public static Loaded load(Database db, UUID gameId, Engine engine, int epoch) {
        Seed seed = PersistenceException.wrapping(
                "reading the seed record of game " + gameId, () -> readSeed(db, gameId));
        List<JournalFold.Record> records = PersistenceException.wrapping(
                "reading the command log of game " + gameId, () -> readRecords(db, gameId));
        JournalFold.Result fold = JournalFold.fromScratch(seed, records, engine);
        PostgresJournal journal = new PostgresJournal(db, gameId, seed, epoch, fold.entries());
        return new Loaded(fold.state(), journal, fold.nextSeq());
    }

    @Override
    public Seed seed() {
        return seed;
    }

    /** The {@code game.id} this journal writes. */
    public UUID gameId() {
        return gameId;
    }

    /** The fencing lease this journal stamps on every row and checks on every append. */
    public int epoch() {
        return epoch;
    }

    /**
     * Commits one batch: the entry, its events, and the {@code last_seq} progress marker, in one
     * transaction. See the class javadoc for why this is structured the way it is; the short version
     * is that it must be <b>definitive</b> — on return the batch is durable, and on throw it
     * definitively is not.
     *
     * <h2>The hole this contract had, and how it is closed</h2>
     * An earlier version violated its own contract in a way worth recording, because the failure was
     * silent and the reasoning that produced it looked sound. Container A, holding epoch 1, appends
     * {@code firstSeq = 5}; the transaction <b>commits at the server</b> and the socket then dies
     * before the acknowledgement, so pgjdbc raises {@code 08006} and {@link SqlErrors} retries.
     * Meanwhile a manager decides A is dead and starts container B, which acquires epoch 2. On the
     * retry, statement 1's {@code WHERE EXISTS (epoch = 1)} no longer matches, so it reports 0 rows;
     * {@link #disambiguate} correctly finds our own command stored and returns success — but the old
     * code then went on to re-run statement 3, whose {@code WHERE epoch = 1} matched nothing, and
     * threw {@code JournalFenced}. Seqs 5 and 6 were durable, yet {@code append} threw: the
     * in-memory entry list silently lost a batch that was in the archive (so SSE backfill would skip
     * it), {@code GameHost} rolled {@code nextSeq} back over a durable range, and the player who made
     * the move got a 409 for something permanently recorded.
     *
     * <p>The fix is {@link #commitBatch}'s early return on {@link EntryOutcome#ALREADY_COMMITTED}.
     * The false premise was that statements 2 and 3 needed re-running to repair partial state — but
     * all three share <em>one transaction</em>, so a durable entry implies durable events and a
     * durable marker. There is nothing to repair, and attempting it could only invent a failure.
     * A container that is both durable-and-fenced now learns it on its <em>next</em> append, which
     * is exactly the design (no heartbeat; the check rides on the next write).
     *
     * @throws JournalFencedException if another writer owns this game or this process's lease was
     *         revoked, <b>and this batch is not durable</b> — fatal, and never retried
     * @throws IllegalStateException wrapping any other definitive database failure. {@code
     *         GameHost} catches it, rolls its seq counter back, and reports {@code Unavailable}.
     */
    @Override
    public void append(long firstSeq, Command command, List<Event> events) {
        // Encode ONCE, out here, before any attempt: the retry path compares the stored command
        // against these exact bytes (see the class javadoc).
        String encodedCommand = CommandCodec.encode(command).toString();
        String actor = CommandActor.actorOf(command).leader();
        List<String> encodedEvents = new ArrayList<>(events.size());
        for (Event event : events) {
            encodedEvents.add(OutboundJson.encode(event).toString());
        }

        try {
            SqlErrors.withRetries("append(game=" + gameId + ", firstSeq=" + firstSeq + ")",
                    () -> db.inTransaction(connection ->
                            commitBatch(connection, firstSeq, encodedCommand, actor, encodedEvents)));
        } catch (SQLException e) {
            // Definitive by the time we get here: withRetries has already exhausted the retryable
            // classes, and inTransaction rolled back. Nothing partial is left behind, which is what
            // entitles GameHost to roll its seq counter back over this range.
            throw new IllegalStateException(
                    "failed to durably append seq " + firstSeq + " of game " + gameId
                            + " (SQLState " + e.getSQLState() + "): " + e.getMessage(), e);
        }

        // ONLY after a definitive commit. entriesFrom/size serve SSE backfill from this list, so an
        // entry added before the commit was certain would let a reconnecting client replay an event
        // that never became durable.
        recordInMemory(firstSeq, command, events);
    }

    /**
     * Adds the committed batch to the in-memory list SSE backfill reads, unless {@code firstSeq} is
     * already recorded.
     *
     * <p>The guard exists because {@code append} is genuinely idempotent at the database — calling
     * it twice with identical arguments is a supported, definitively-successful operation — and it
     * would be incoherent for the in-memory mirror not to be idempotent too. Without this, a second
     * identical call leaves two {@code Entry} objects for one durable row, which
     * {@code GameHost.resumeSeqFrom} and every SSE backfill would then read as two committed
     * batches. {@code GameHost}'s single writer never issues the same {@code firstSeq} twice, so
     * this is defence against misuse rather than a live path — but "the database is idempotent and
     * the cache in front of it is not" is precisely the kind of asymmetry that surfaces much later
     * as an unexplainable duplicate.
     *
     * <p>Checks from the tail: appends arrive in ascending {@code firstSeq} order from one writer,
     * so the duplicate — if any — is always the last element.
     */
    private void recordInMemory(long firstSeq, Command command, List<Event> events) {
        if (!entries.isEmpty() && entries.get(entries.size() - 1).firstSeq() >= firstSeq) {
            return;
        }
        entries.add(new Entry(firstSeq, command, List.copyOf(events)));
    }

    /**
     * What statement 1 established about the batch. Distinguishing these two is <b>load-bearing</b>,
     * not bookkeeping: see {@link #commitBatch}.
     */
    private enum EntryOutcome {

        /** This attempt inserted the entry. Its events and progress marker still need writing. */
        INSERTED_NOW,

        /**
         * The entry — carrying <em>our</em> command — was already durable before this attempt ran.
         * Because all three statements commit in <b>one transaction</b>, its events and its {@code
         * last_seq} are necessarily durable too, so there is nothing left to do.
         */
        ALREADY_COMMITTED
    }

    /** One attempt at the three-statement transaction. Runs on {@code inTransaction}'s connection. */
    private Void commitBatch(Connection connection, long firstSeq, String encodedCommand,
                             String actor, List<String> encodedEvents) throws SQLException {
        int inserted = insertEntry(connection, firstSeq, encodedCommand, actor, encodedEvents.size());
        EntryOutcome outcome = inserted == 1
                ? EntryOutcome.INSERTED_NOW
                // Ambiguous by construction — resolve it, never guess. Returns ALREADY_COMMITTED if
                // a previous attempt of ours committed this exact batch; throws otherwise.
                : disambiguate(connection, firstSeq, encodedCommand);

        if (outcome == EntryOutcome.ALREADY_COMMITTED) {
            // RETURN IMMEDIATELY — do not run statements 2 and 3. This is the fix for the hole
            // described at length on `append`: the batch is already durable, so re-running the
            // progress marker can only ever *manufacture* a failure. Concretely, if our lease was
            // revoked after the earlier attempt committed, `UPDATE ... WHERE epoch = <ours>` matches
            // nothing and would throw JournalFenced over a batch that is in the permanent record —
            // breaking the definitive-append contract that GameHost's seq rollback depends on.
            //
            // Skipping them is not merely safe, it is exactly right: statements 1-3 commit in ONE
            // transaction, so an entry row carrying our command cannot exist without its events and
            // its last_seq having committed alongside it. There is no partial state to repair.
            return null;
        }

        insertEvents(connection, firstSeq, encodedEvents, outcome);

        long lastSeq = firstSeq + encodedEvents.size() - 1;
        try (PreparedStatement statement = connection.prepareStatement(UPDATE_LAST_SEQ)) {
            statement.setLong(1, lastSeq);
            statement.setObject(2, gameId);
            statement.setInt(3, epoch);
            if (statement.executeUpdate() == 0) {
                // Reachable only on the INSERTED_NOW path (the other returned above), where
                // statement 1's own WHERE EXISTS *did* confirm our lease moments ago — so a zero
                // here means the epoch was bumped by another container in between. Throwing rolls
                // the whole transaction back, taking the entry this attempt just inserted with it:
                // nothing of ours is durable, so this is still a definitive not-committed.
                throw new JournalFencedException(
                        "epoch " + epoch + " was revoked while committing seq " + firstSeq
                                + " of game " + gameId + " — another container has taken over");
            }
        }
        return null;
    }

    private int insertEntry(Connection connection, long firstSeq, String encodedCommand,
                            String actor, int eventCount) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(INSERT_ENTRY)) {
            statement.setObject(1, gameId);
            statement.setLong(2, firstSeq);
            statement.setInt(3, eventCount);
            statement.setString(4, actor);
            statement.setString(5, encodedCommand);
            statement.setInt(6, epoch);
            statement.setObject(7, gameId);
            statement.setInt(8, epoch);
            return statement.executeUpdate();
        }
    }

    /**
     * Resolves statement 1's 0-row outcome to a definitive answer, exactly per P2 task 3's table.
     * One query, four cases, no guessing:
     *
     * <table>
     *   <caption>Interpreting the 0-row insert</caption>
     *   <tr><th>Result</th><th>Meaning</th><th>Action</th></tr>
     *   <tr><td>{@code stored_command} equals ours</td>
     *       <td>A previous attempt did commit — the ambiguous-network-failure case retries exist for</td>
     *       <td><b>Success.</b> Return {@link EntryOutcome#ALREADY_COMMITTED}.</td></tr>
     *   <tr><td>{@code stored_command} is a different command</td>
     *       <td>Another writer owns this seq</td>
     *       <td>{@link JournalFencedException}. Do not retry.</td></tr>
     *   <tr><td>{@code stored_command} is null and {@code current_epoch != epoch}</td>
     *       <td>Our lease was revoked</td>
     *       <td>{@link JournalFencedException}.</td></tr>
     *   <tr><td>{@code stored_command} is null and {@code current_epoch == epoch}</td>
     *       <td>Should be impossible</td>
     *       <td>{@link IllegalStateException} — fail loudly rather than invent an interpretation.</td></tr>
     * </table>
     *
     * <p>The comparison is on the <em>parsed</em> JSON, not the raw text: the {@code command} column
     * is {@code jsonb}, which normalizes key order and whitespace, so a byte comparison against our
     * own encoding would report a spurious mismatch — and a spurious mismatch here is read as "another
     * writer owns this seq", i.e. it would take a healthy game down. {@code CommandCodec.decode} is
     * order-insensitive for exactly this reason (plan.md §6 decision 4).
     *
     * <p>A row absent altogether (no {@code game} row at all) also lands in the loud case: the
     * {@code LEFT JOIN} is on the {@code game} side, so an empty result set means the game itself is
     * gone, which is not a scenario any interpretation should paper over.
     *
     * <p><b>The entry lookup deliberately does <em>not</em> filter on {@code e.epoch = :epoch.}</b>
     * It was tempting — it would make the classification look more self-contained — but it is
     * actively wrong: a batch carrying our command at our seq is durable no matter which epoch
     * stamped it, and filtering it out would drop us into the "no entry + epoch moved" branch and
     * throw a fencing error over a batch that is in the permanent record. That is precisely the
     * class of bug {@link #commitBatch}'s early return exists to prevent. Durability is a property
     * of the row, not of who wrote it.
     *
     * @return {@link EntryOutcome#ALREADY_COMMITTED} — the only non-throwing outcome. It is returned
     *         rather than being a bare {@code void} so the caller is forced to notice that "statement
     *         1 wrote nothing" and "the batch is not durable" are different statements.
     */
    private EntryOutcome disambiguate(Connection connection, long firstSeq, String encodedCommand)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(DISAMBIGUATE)) {
            statement.setLong(1, firstSeq);
            statement.setObject(2, gameId);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    throw new IllegalStateException(
                            "game " + gameId + " has no row at all while appending seq " + firstSeq
                                    + " — the game was deleted out from under a live container");
                }
                String storedCommand = rows.getString("stored_command");
                int currentEpoch = rows.getInt("current_epoch");

                if (storedCommand != null) {
                    if (jsonEquals(storedCommand, encodedCommand)) {
                        // A previous attempt of ours committed. Definitively a success — and, since
                        // all three statements share one transaction, completely so.
                        if (currentEpoch != epoch) {
                            LOG.warn("seq {} of game {} was already committed by an earlier attempt "
                                            + "under epoch {}, but the game has since moved to epoch {} — "
                                            + "this batch IS durable and is reported as committed; the "
                                            + "fencing failure will surface on the next append",
                                    firstSeq, gameId, epoch, currentEpoch);
                        }
                        return EntryOutcome.ALREADY_COMMITTED;
                    }
                    throw new JournalFencedException(
                            "seq " + firstSeq + " of game " + gameId + " is already owned by a different "
                                    + "command — another writer is live for this game. Stored: " + storedCommand);
                }
                if (currentEpoch != epoch) {
                    throw new JournalFencedException(
                            "epoch lease revoked for game " + gameId + ": this container holds epoch "
                                    + epoch + ", the game is now at epoch " + currentEpoch
                                    + " — another container has taken over");
                }
                // Rare but genuinely reachable, and NOT worth accusing the idempotency scheme over:
                // PostgreSQL's ON CONFLICT DO NOTHING can report 0 rows when a concurrent
                // transaction held a speculative insert on this key and then rolled back, leaving
                // no row for the follow-up SELECT to find. With one writer per game that should
                // never arise, so it is still worth failing loudly rather than silently retrying —
                // but the first thing to check is whether a second writer is live, not the code.
                throw new IllegalStateException(
                        "the entry insert for seq " + firstSeq + " of game " + gameId + " affected 0 rows, "
                                + "yet no entry exists at that seq and epoch " + epoch + " is still current. "
                                + "Most likely a concurrent writer's speculative insert on this key rolled "
                                + "back mid-flight — which should be impossible with the one-writer-per-game "
                                + "invariant, so check for a second live container before suspecting the "
                                + "append logic (persistence/plan.md P2 task 3).");
            }
        }
    }

    /**
     * Statement 2, batched. A cascade can emit a dozen events; a dozen round trips per command is
     * the difference between a ~2 ms and a ~30 ms commit, on the path {@code GameHost.submit} — and
     * therefore the HTTP response — blocks on.
     *
     * <p><b>The batch's update counts are checked, not discarded.</b> Statement 1's zero-row outcome
     * gets a rigorous four-case disambiguation; it would be incoherent to let statement 2 swallow the
     * same signal. With {@code ON CONFLICT (game_id, seq) DO NOTHING}, an event that fails to land
     * reports 0 instead of raising — so discarding the counts would let {@code append} return
     * success, advance {@code last_seq}, and leave an entry claiming {@code event_count = N} backed
     * by fewer than N rows. Nothing downstream would ever notice: events are derived data, never
     * folded on load, so the archive would simply be quietly wrong.
     *
     * <p>Only ever called on the {@link EntryOutcome#INSERTED_NOW} path (the already-committed path
     * returns before reaching it), where the entry row did not exist a moment ago. The composite FK
     * means no event row can reference a non-existent entry, so <b>every insert here must report
     * exactly 1</b>. A 0 means some other entry already owns that {@code seq} — a real seq collision
     * — and throwing rolls the whole transaction back, keeping the append definitive.
     *
     * <p>Some drivers/batch sizes report {@link Statement#SUCCESS_NO_INFO} instead of a count. That
     * is not treated as success-by-default: the code falls back to counting the rows that actually
     * exist in the seq range, inside the same transaction.
     */
    private void insertEvents(Connection connection, long firstSeq, List<String> encodedEvents,
                             EntryOutcome outcome) throws SQLException {
        if (encodedEvents.isEmpty()) {
            // The schema's CHECK (event_count > 0) means this is unreachable via a real commit;
            // guarded anyway so an empty batch degenerates to a no-op rather than an empty
            // executeBatch of ambiguous driver behavior.
            return;
        }
        int[] counts;
        try (PreparedStatement statement = connection.prepareStatement(INSERT_EVENT)) {
            for (int i = 0; i < encodedEvents.size(); i++) {
                statement.setObject(1, gameId);
                // seq = firstSeq + i: exactly what GameHost.fanOut assigned these same events.
                statement.setLong(2, firstSeq + i);
                statement.setLong(3, firstSeq);
                statement.setString(4, encodedEvents.get(i));
                statement.addBatch();
            }
            counts = statement.executeBatch();
        }
        verifyEventsLanded(connection, firstSeq, encodedEvents.size(), counts, outcome);
    }

    /** Turns statement 2's update counts into a definitive answer, or throws. See {@link #insertEvents}. */
    private void verifyEventsLanded(Connection connection, long firstSeq, int expected,
                                    int[] counts, EntryOutcome outcome) throws SQLException {
        if (counts.length != expected) {
            throw new IllegalStateException(
                    "the event batch for seq " + firstSeq + " of game " + gameId + " reported "
                            + counts.length + " results for " + expected + " statements — the JDBC driver "
                            + "did not execute the batch this code built");
        }
        int inserted = 0;
        boolean driverDidNotSay = false;
        for (int count : counts) {
            if (count == Statement.SUCCESS_NO_INFO) {
                driverDidNotSay = true;
            } else if (count == Statement.EXECUTE_FAILED) {
                throw new IllegalStateException(
                        "an event insert in the batch for seq " + firstSeq + " of game " + gameId
                                + " reported EXECUTE_FAILED");
            } else {
                inserted += count;
            }
        }

        if (!driverDidNotSay) {
            if (inserted != expected) {
                throw new IllegalStateException(
                        "only " + inserted + " of " + expected + " events for seq " + firstSeq
                                + " of game " + gameId + " were inserted (outcome " + outcome + "). "
                                + "ON CONFLICT DO NOTHING swallowed the rest, which means another entry "
                                + "already owns one of these seqs — a genuine seq collision, not a "
                                + "transient fault. Rolling back rather than committing an entry whose "
                                + "event_count outruns its stored events.");
            }
            return;
        }

        // The driver declined to report per-row counts. Do not assume; ask.
        long lastSeq = firstSeq + expected - 1;
        try (PreparedStatement statement = connection.prepareStatement(COUNT_EVENTS_IN_RANGE)) {
            statement.setObject(1, gameId);
            statement.setLong(2, firstSeq);
            statement.setLong(3, lastSeq);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                int present = rows.getInt(1);
                if (present != expected) {
                    throw new IllegalStateException(
                            "after inserting the event batch for seq " + firstSeq + " of game " + gameId
                                    + ", only " + present + " of " + expected + " events exist in seqs ["
                                    + firstSeq + ", " + lastSeq + "] — refusing to commit an entry whose "
                                    + "event_count outruns its stored events");
                }
            }
        }
    }

    @Override
    public List<Entry> entriesFrom(long seq) {
        return entries.stream().filter(entry -> entry.firstSeq() >= seq).toList();
    }

    @Override
    public int size() {
        return entries.size();
    }

    // -- load-side reads --

    private static Seed readSeed(Database db, UUID gameId) throws SQLException {
        return db.inTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(SELECT_SEED)) {
                statement.setObject(1, gameId);
                try (ResultSet rows = statement.executeQuery()) {
                    if (!rows.next()) {
                        throw new IllegalStateException(
                                "no game row for id " + gameId + " — a container was pointed at a game "
                                        + "that was never provisioned (SCBG_GAME_ID)");
                    }
                    return decodeSeed(rows.getString("players"), rows.getString("ruleset"),
                            rows.getLong("seed"));
                }
            }
        });
    }

    private static List<JournalFold.Record> readRecords(Database db, UUID gameId) throws SQLException {
        return db.inTransaction(connection -> {
            List<JournalFold.Record> records = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(SELECT_ENTRIES)) {
                statement.setObject(1, gameId);
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        records.add(new JournalFold.Record(
                                rows.getLong("first_seq"),
                                rows.getInt("event_count"),
                                CommandCodec.decode(parse(rows.getString("command")))));
                    }
                }
            }
            return records;
        });
    }

    // -- encoding helpers --

    static Seed decodeSeed(String playersJson, String rulesetJson, long seedValue) {
        JsonNode playersNode = parse(playersJson);
        List<PlayerId> players = new ArrayList<>();
        for (JsonNode player : playersNode) {
            players.add(new PlayerId(player.asText()));
        }
        Ruleset ruleset = RulesetCodec.decode(parse(rulesetJson));
        return new Seed(TreePVector.from(players), ruleset, seedValue);
    }

    private static JsonNode parse(String json) {
        try {
            return OutboundJson.mapper().readTree(json);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("malformed JSON read back from the database: " + json, e);
        }
    }

    /** Structural JSON equality — see {@link #disambiguate} on why this must not be a byte compare. */
    static boolean jsonEquals(String left, String right) {
        return parse(left).equals(parse(right));
    }
}
