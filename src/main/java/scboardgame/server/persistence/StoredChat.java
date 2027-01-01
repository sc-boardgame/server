package scboardgame.server.persistence;

import engine.state.PlayerId;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import scboardgame.server.chat.ChatMessage;
import scboardgame.server.chat.ChatStore;

/** The chat of one game in the database. A failure only costs what a restart would have kept: it never reaches the players. */
public final class StoredChat implements ChatStore {

    private static final Logger LOG = LoggerFactory.getLogger(StoredChat.class);

    /** Of every game: a game lasts 30 days at most, and no other program tidies up this table. */
    private static final String FORGET = "DELETE FROM chat_message WHERE said_at < now() - interval '31 days'";

    private static final String NEWEST =
            "SELECT id, seat, ai, said_at, text FROM chat_message WHERE game_id = ? ORDER BY id DESC LIMIT ?";

    private static final String INSERT =
            "INSERT INTO chat_message (game_id, id, seat, ai, said_at, text) VALUES (?, ?, ?, ?, ?, ?)";

    private final Database db;
    private final UUID gameId;

    public StoredChat(Database db, UUID gameId) {
        this.db = db;
        this.gameId = gameId;
    }

    /** Also deletes what is too old, in every game. */
    @Override
    public List<ChatMessage> newest(int count) {
        try {
            return PersistenceException.wrapping("reading the chat of game " + gameId, () -> db.inTransaction(connection -> {
                try (PreparedStatement forget = connection.prepareStatement(FORGET)) {
                    forget.executeUpdate();
                }
                try (PreparedStatement newest = connection.prepareStatement(NEWEST)) {
                    newest.setObject(1, gameId);
                    newest.setInt(2, count);
                    List<ChatMessage> messages = new ArrayList<>();
                    try (ResultSet rows = newest.executeQuery()) {
                        while (rows.next()) {
                            messages.add(new ChatMessage(rows.getLong("id"), new PlayerId(rows.getString("seat")), rows.getBoolean("ai"),
                                    rows.getTimestamp("said_at").toInstant(), rows.getString("text")));
                        }
                    }
                    return messages.reversed();
                }
            }));
        } catch (PersistenceException e) {
            LOG.error("the chat of game {} could not be read and starts empty", gameId, e);
            return List.of();
        }
    }

    @Override
    public void save(ChatMessage message) {
        try {
            PersistenceException.wrapping("saving a chat message of game " + gameId, () -> db.inTransaction(connection -> {
                try (PreparedStatement insert = connection.prepareStatement(INSERT)) {
                    insert.setObject(1, gameId);
                    insert.setLong(2, message.id());
                    insert.setString(3, message.from().leader());
                    insert.setBoolean(4, message.ai());
                    insert.setTimestamp(5, Timestamp.from(message.at()));
                    insert.setString(6, message.text());
                    return insert.executeUpdate();
                }
            }));
        } catch (PersistenceException e) {
            LOG.error("a chat message of game {} could not be saved", gameId, e);
        }
    }
}
