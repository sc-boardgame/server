package scboardgame.server.chat;

import java.util.List;

/** Where the chat is kept, so that a restart of the server does not empty it. */
public interface ChatStore {

    /** Keeps nothing. */
    ChatStore NONE = new ChatStore() {
        @Override
        public List<ChatMessage> newest(int count) {
            return List.of();
        }

        @Override
        public void save(ChatMessage message) {
            // only in memory
        }
    };

    /** The last {@code count} messages, oldest first. */
    List<ChatMessage> newest(int count);

    void save(ChatMessage message);
}
