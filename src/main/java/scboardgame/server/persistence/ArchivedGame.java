package scboardgame.server.persistence;

import com.fasterxml.jackson.core.JsonProcessingException;
import engine.Engine;
import engine.ReduceResult;
import engine.event.Event;
import engine.state.GameState;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import scboardgame.server.codec.CommandCodec;
import scboardgame.server.codec.DecodeError;
import scboardgame.server.codec.OutboundJson;
import scboardgame.server.host.Journal;

/**
 * A stored game read back to be watched. Takes no lease and writes nothing, so it may read a
 * finished or an abandoned game.
 *
 * <p>The game may be older than this build, and today's rules may no longer play it the way it went.
 * {@link PostgresJournal#load} refuses such a game; this one ends just before the first command that
 * is refused or does something else than it did then.
 *
 * @param last  the state after the last of {@code entries}
 * @param whole whether {@code entries} is all there is, rather than ending early
 */
public record ArchivedGame(Journal.Seed seed, List<Journal.Entry> entries, GameState last, boolean whole) {

    private static final Logger LOG = LoggerFactory.getLogger(ArchivedGame.class);

    private static final String SELECT_ENTRIES = """
            SELECT e.first_seq, e.command,
                   ARRAY(SELECT v.event ->> '@kind' FROM game_event v
                          WHERE v.game_id = e.game_id AND v.entry_first_seq = e.first_seq
                          ORDER BY v.seq) AS kinds
              FROM game_entry e
             WHERE e.game_id = ?
             ORDER BY e.first_seq
            """;

    /** One command as it was stored, with the kinds of the events it led to at the time. */
    private record Stored(long firstSeq, String command, List<String> kinds) {
    }

    /** @throws IllegalStateException if there is no such game */
    public static ArchivedGame load(Database db, UUID gameId, Engine engine) {
        Journal.Seed seed = PersistenceException.wrapping(
                "reading the seed record of game " + gameId, () -> PostgresJournal.readSeed(db, gameId));
        List<Stored> stored = PersistenceException.wrapping(
                "reading the command log of game " + gameId, () -> readStored(db, gameId));

        GameState state = GameState.newGame(seed.players(), seed.ruleset(), seed.seed());
        List<Journal.Entry> entries = new ArrayList<>();
        for (Stored record : stored) {
            Played played = play(engine, state, record);
            if (played == null) {
                LOG.warn("game {} was played under older rules; its replay ends before seq {} ({} of {} commands): {}",
                        gameId, record.firstSeq(), entries.size(), stored.size(), record.command());
                return new ArchivedGame(seed, List.copyOf(entries), state, false);
            }
            entries.add(played.entry());
            state = played.state();
        }
        return new ArchivedGame(seed, List.copyOf(entries), state, true);
    }

    private record Played(Journal.Entry entry, GameState state) {
    }

    /** The command played again, or {@code null} if it does not go the way it went. */
    private static Played play(Engine engine, GameState state, Stored record) {
        try {
            var command = CommandCodec.decode(OutboundJson.mapper().readTree(record.command()));
            if (engine.reduce(state, command) instanceof ReduceResult.Reduced reduced
                    && kinds(reduced.events()).equals(record.kinds())) {
                return new Played(new Journal.Entry(record.firstSeq(), command, reduced.events()), reduced.state());
            }
        } catch (DecodeError | JsonProcessingException e) {
            LOG.debug("a stored command is no longer readable", e);
        }
        return null;
    }

    private static List<String> kinds(List<Event> events) {
        return events.stream().map(event -> OutboundJson.encode(event).path(OutboundJson.KIND_KEY).asText()).toList();
    }

    private static List<Stored> readStored(Database db, UUID gameId) throws SQLException {
        return db.inTransaction(connection -> {
            List<Stored> stored = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(SELECT_ENTRIES)) {
                statement.setObject(1, gameId);
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        String[] kinds = (String[]) rows.getArray("kinds").getArray();
                        stored.add(new Stored(rows.getLong("first_seq"), rows.getString("command"), Arrays.asList(kinds)));
                    }
                }
            }
            return stored;
        });
    }
}
