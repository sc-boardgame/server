package scboardgame.server.chat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import engine.state.PlayerId;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ChatRoomTest {

    private static final PlayerId ONE = new PlayerId("player1");
    private static final PlayerId TWO = new PlayerId("player2");

    private final Ticking clock = new Ticking();
    private final List<ChatMessage> heard = new ArrayList<>();
    private final ChatRoom room = new ChatRoom(clock, heard::add);

    @Test
    void everyoneHearsAMessageAndItCanBeReadLater() {
        ChatMessage first = room.say(ONE, false, "  good\nluck  ");
        ChatMessage second = room.say(TWO, true, "you will need it");

        assertEquals("good luck", first.text());
        assertTrue(second.ai());
        assertEquals(List.of(first, second), heard);
        assertEquals(List.of(first, second), room.after(0));
        assertEquals(List.of(second), room.after(first.id()));
        assertEquals(List.of(), room.after(second.id()));
    }

    @Test
    void idsGrowWithinAMillisecondAndAcrossARestart() {
        long last = room.say(ONE, false, "a").id();
        assertTrue(room.say(ONE, false, "b").id() > last);

        clock.now = clock.now.plusSeconds(1);
        ChatRoom restarted = new ChatRoom(clock, heard::add);
        assertTrue(restarted.say(ONE, false, "c").id() > heard.get(1).id());
    }

    @Test
    void whatNobodyCanSeeIsTakenOut() {
        String tags = new StringBuilder().appendCodePoint(0xE0049).appendCodePoint(0xE0047).appendCodePoint(0xE0101).toString();
        assertEquals("a b c", room.say(ONE, false, "a" + tags + "b\u202E\u200B\u2028c").text());
        String family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67 \u2764\uFE0F";
        assertEquals(family, room.say(ONE, false, family).text());
        assertFalse(assertThrows(ChatRefusedException.class, () -> room.say(ONE, false, " \u200B\n" + tags)).tooFast());
    }

    @Test
    void aMessageThatIsTooLongIsRefused() {
        room.say(ONE, false, "x".repeat(ChatRoom.MAX_LENGTH));
        assertThrows(ChatRefusedException.class, () -> room.say(ONE, false, "x".repeat(ChatRoom.MAX_LENGTH + 1)));
        assertEquals(1, heard.size());
    }

    @Test
    void aSeatThatSendsTooMuchHasToWaitAndTheOthersDoNot() {
        for (int i = 0; i < ChatRoom.BURST; i++) {
            room.say(ONE, false, "spam " + i);
        }
        assertTrue(assertThrows(ChatRefusedException.class, () -> room.say(ONE, false, "more spam")).tooFast());
        room.say(TWO, false, "stop it");

        clock.now = clock.now.plus(ChatRoom.WINDOW);
        room.say(ONE, false, "sorry");
        assertEquals(ChatRoom.BURST + 2, heard.size());
    }

    @Test
    void onlyTheNewestMessagesAreKept() {
        for (int i = 0; i <= ChatRoom.KEPT; i++) {
            clock.now = clock.now.plus(Duration.ofMinutes(1));
            room.say(ONE, false, "message " + i);
        }
        assertEquals(ChatRoom.KEPT, room.after(0).size());
        assertEquals("message 1", room.after(0).getFirst().text());
    }

    private static final class Ticking extends Clock {
        private Instant now = Instant.parse("2026-12-27T20:00:00Z");

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
