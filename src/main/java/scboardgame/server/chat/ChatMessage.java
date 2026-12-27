package scboardgame.server.chat;

import engine.state.PlayerId;
import java.time.Instant;

/**
 * One line of the chat, the same for every seat.
 *
 * @param id grows with every message, also across a restart of the server
 * @param ai whether the seat said that a program wrote it
 */
public record ChatMessage(long id, PlayerId from, boolean ai, Instant at, String text) {
}
