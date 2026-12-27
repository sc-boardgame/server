package scboardgame.server.chat;

/** A message the {@link ChatRoom} does not take; the text is meant for its author. */
public final class ChatRefusedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final boolean tooFast;

    ChatRefusedException(String message, boolean tooFast) {
        super(message);
        this.tooFast = tooFast;
    }

    /** Whether the same message is fine a little later. */
    public boolean tooFast() {
        return tooFast;
    }
}
