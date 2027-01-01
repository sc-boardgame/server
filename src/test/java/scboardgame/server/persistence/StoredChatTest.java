package scboardgame.server.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import engine.catalog.CatalogExporter;
import engine.state.PlayerId;
import engine.state.Ruleset;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pcollections.HashTreePSet;
import org.pcollections.TreePVector;
import scboardgame.server.chat.ChatMessage;
import scboardgame.server.chat.ChatRoom;
import scboardgame.server.host.Journal;

class StoredChatTest extends PostgresTestBase {

    private static final PlayerId ONE = new PlayerId("player1");
    private static final PlayerId TWO = new PlayerId("player2");

    @BeforeEach
    void isolate() {
        truncateSharedTables();
    }

    private static UUID game() {
        return new GameRegistry(sharedDatabase()).create(
                new Journal.Seed(TreePVector.from(List.of(ONE, TWO)), new Ruleset(false, HashTreePSet.empty()), 1),
                CatalogExporter.CATALOG_SCHEMA_VERSION, BuildInfo.load());
    }

    private static ChatRoom room(UUID game, Instant now) {
        return new ChatRoom(Clock.fixed(now, ZoneOffset.UTC), _ -> { }, new StoredChat(sharedDatabase(), game));
    }

    @Test
    void aRestartedServerStillHasTheChatOfItsGame() {
        UUID game = game();
        Instant now = Instant.now();
        ChatRoom before = room(game, now);
        before.say(ONE, false, "good luck");
        before.say(TWO, true, "you will need it \uD83D\uDE08");
        room(game(), now).say(ONE, false, "another game");

        ChatRoom after = room(game, now.minusSeconds(60));
        List<ChatMessage> kept = after.after(0);
        assertEquals(List.of("good luck", "you will need it \uD83D\uDE08"), kept.stream().map(ChatMessage::text).toList());
        assertEquals(before.after(0).getLast().id(), kept.getLast().id());
        assertTrue(kept.getLast().ai());
        assertEquals(TWO, kept.getLast().from());
        assertTrue(after.say(ONE, false, "back").id() > kept.getLast().id(), "also if the clock was set back");
    }

    @Test
    void oldMessagesAreDeleted() {
        UUID game = game();
        room(game, Instant.now().minus(Duration.ofDays(32))).say(ONE, false, "long ago");
        room(game, Instant.now().minus(Duration.ofDays(30))).say(ONE, false, "in time");

        assertEquals(List.of("in time"), room(game, Instant.now()).after(0).stream().map(ChatMessage::text).toList());
        assertEquals(1, SqlProbe.queryInt("SELECT count(*) FROM chat_message WHERE game_id = ?", game));
    }

    @Test
    void aMessageThatCannotBeSavedIsStillSaid() {
        ChatRoom room = room(UUID.randomUUID(), Instant.now());
        assertEquals("hello", room.say(ONE, false, "hello").text());
        assertEquals(1, room.after(0).size());
    }
}
