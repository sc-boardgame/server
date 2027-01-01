package scboardgame.server.chat;

import engine.state.PlayerId;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * The chat of one game: takes a message, keeps it and hands it to {@code everyone}.
 *
 * <p>Some readers are language models paid for by a player, so a message is short, a seat cannot
 * send many at once, and characters nobody can see are taken out.
 */
public final class ChatRoom {

    /** Longest message, in UTF-16 units, as a browser's {@code maxlength} counts them. */
    public static final int MAX_LENGTH = 300;

    /** A seat may send this many messages per {@link #WINDOW}. */
    public static final int BURST = 5;

    public static final Duration WINDOW = Duration.ofSeconds(10);

    /** Older messages are forgotten. */
    static final int KEPT = 500;

    /**
     * Characters that hide text or reorder it: line breaks, writing direction overrides, invisible
     * tags and variation selectors. The two joiners stay, since emoji and several scripts are
     * written with them.
     */
    private static final Pattern UNSEEN =
            Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Co}\\p{Cs}\\p{Zl}\\p{Zp}\\x{E0100}-\\x{E01EF}&&[^\\u200C\\u200D]]");

    private static final Pattern SPACES = Pattern.compile("\\s+");

    private final Clock clock;
    private final Consumer<ChatMessage> everyone;
    private final ChatStore store;
    private final Deque<ChatMessage> messages = new ArrayDeque<>();
    private final Map<PlayerId, Deque<Instant>> recent = new HashMap<>();
    private long lastId;

    public ChatRoom(Clock clock, Consumer<ChatMessage> everyone) {
        this(clock, everyone, ChatStore.NONE);
    }

    public ChatRoom(Clock clock, Consumer<ChatMessage> everyone, ChatStore store) {
        this.clock = clock;
        this.everyone = everyone;
        this.store = store;
        messages.addAll(store.newest(KEPT));
        lastId = messages.isEmpty() ? 0 : messages.getLast().id();
    }

    /**
     * @throws ChatRefusedException if the message is empty or too long, or the seat has to wait
     */
    public synchronized ChatMessage say(PlayerId from, boolean ai, String raw) {
        if (raw.length() > MAX_LENGTH) {
            throw new ChatRefusedException("a message has at most " + MAX_LENGTH + " characters", false);
        }
        String text = SPACES.matcher(UNSEEN.matcher(raw).replaceAll(" ")).replaceAll(" ").trim();
        if (text.isEmpty()) {
            throw new ChatRefusedException("the message is empty", false);
        }
        Instant now = clock.instant();
        Deque<Instant> sent = recent.computeIfAbsent(from, _ -> new ArrayDeque<>());
        while (!sent.isEmpty() && !sent.peekFirst().isAfter(now.minus(WINDOW))) {
            sent.removeFirst();
        }
        if (sent.size() >= BURST) {
            throw new ChatRefusedException("too many messages at once, wait a few seconds", true);
        }
        sent.addLast(now);

        // From the clock, so that a client which has seen the messages of before a restart does not take new ones for old.
        lastId = Math.max(lastId + 1, now.toEpochMilli());
        ChatMessage message = new ChatMessage(lastId, from, ai, now, text);
        messages.addLast(message);
        if (messages.size() > KEPT) {
            messages.removeFirst();
        }
        everyone.accept(message);
        store.save(message);
        return message;
    }

    /** What was said after the message {@code id}, oldest first; {@code 0} for all of it. */
    public synchronized List<ChatMessage> after(long id) {
        return messages.stream().filter(m -> m.id() > id).toList();
    }
}
