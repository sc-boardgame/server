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
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.pcollections.TreePVector;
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
     * @throws IllegalStateException if {@code gameId} has no {@code game} row, or if the current
     *         reducer refuses a recorded command (the fold names the offending {@code first_seq})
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
     * @throws JournalFencedException if another writer owns this game or this process's lease was
     *         revoked — fatal, and never retried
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
        entries.add(new Entry(firstSeq, command, List.copyOf(events)));
    }

    /** One attempt at the three-statement transaction. Runs on {@code inTransaction}'s connection. */
    private Void commitBatch(Connection connection, long firstSeq, String encodedCommand,
                             String actor, List<String> encodedEvents) throws SQLException {
        int inserted = insertEntry(connection, firstSeq, encodedCommand, actor, encodedEvents.size());
        if (inserted == 0) {
            // Ambiguous by construction — resolve it, never guess. Throws if this is not our row;
            // returns normally if a previous attempt of ours already committed it, in which case
            // statements 2 and 3 below still run (both idempotent) so a crash between them on that
            // earlier attempt cannot leave the events or last_seq permanently behind the entry.
            disambiguate(connection, firstSeq, encodedCommand);
        }

        insertEvents(connection, firstSeq, encodedEvents);

        long lastSeq = firstSeq + encodedEvents.size() - 1;
        try (PreparedStatement statement = connection.prepareStatement(UPDATE_LAST_SEQ)) {
            statement.setLong(1, lastSeq);
            statement.setObject(2, gameId);
            statement.setInt(3, epoch);
            if (statement.executeUpdate() == 0) {
                // The entry above proved our lease was good; if the marker update now matches no
                // row, the lease was revoked between the two statements. Throwing rolls the whole
                // transaction back, so the entry we just inserted does not survive — still
                // definitive, just definitively-not-committed.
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
     *       <td><b>Success.</b> Return normally.</td></tr>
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
     */
    private void disambiguate(Connection connection, long firstSeq, String encodedCommand) throws SQLException {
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
                        return; // A previous attempt of ours committed. Definitively a success.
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
                throw new IllegalStateException(
                        "unreachable: the entry insert for seq " + firstSeq + " of game " + gameId
                                + " affected 0 rows, yet no entry exists at that seq and epoch " + epoch
                                + " is still current. This is a bug in the append idempotency scheme "
                                + "(persistence/plan.md P2 task 3), not a transient fault.");
            }
        }
    }

    /**
     * Statement 2, batched. A cascade can emit a dozen events; a dozen round trips per command is
     * the difference between a ~2 ms and a ~30 ms commit, on the path {@code GameHost.submit} — and
     * therefore the HTTP response — blocks on.
     */
    private void insertEvents(Connection connection, long firstSeq, List<String> encodedEvents)
            throws SQLException {
        if (encodedEvents.isEmpty()) {
            // The schema's CHECK (event_count > 0) means this is unreachable via a real commit;
            // guarded anyway so an empty batch degenerates to a no-op rather than an empty
            // executeBatch of ambiguous driver behavior.
            return;
        }
        try (PreparedStatement statement = connection.prepareStatement(INSERT_EVENT)) {
            for (int i = 0; i < encodedEvents.size(); i++) {
                statement.setObject(1, gameId);
                // seq = firstSeq + i: exactly what GameHost.fanOut assigned these same events.
                statement.setLong(2, firstSeq + i);
                statement.setLong(3, firstSeq);
                statement.setString(4, encodedEvents.get(i));
                statement.addBatch();
            }
            statement.executeBatch();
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
