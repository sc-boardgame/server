package scboardgame.server.auth;

import engine.command.Command;
import engine.state.PlayerId;
import java.lang.reflect.RecordComponent;

/**
 * Extracts "who is acting" from a decoded {@link Command} for the authorization check
 * (architecture.md §6: "assert {@code command.player() == that seat's PlayerId}"). {@code
 * Command} is a sealed interface but does <b>not</b> declare a common {@code player()} accessor —
 * each of its variants independently declares its own {@code PlayerId player} record component
 * (verified against all current permitted subtypes: every one carries it; the only player-less
 * records in {@code Command.java} — {@code Attachment}, {@code Building}, {@code Module} — are
 * nested payloads, not {@code Command} variants in their own right). So {@code command.player()}
 * does not compile; this class finds the {@code "player"} {@link RecordComponent} by name and
 * invokes its accessor reflectively instead, the same technique {@code OutboundJson}/{@code
 * CommandCodec} already use for generic record traversal.
 */
public final class CommandActor {

    private CommandActor() {
    }

    /**
     * @return the {@code player} component of {@code command}.
     * @throws IllegalStateException if {@code command}'s runtime type has no {@code player}
     *         record component at all — a fail-fast guard against a future {@code Command}
     *         variant that breaks the "every variant carries a player" invariant this class
     *         depends on, rather than silently misauthorizing.
     */
    public static PlayerId actorOf(Command command) {
        for (RecordComponent component : command.getClass().getRecordComponents()) {
            if (component.getName().equals("player")) {
                try {
                    return (PlayerId) component.getAccessor().invoke(command);
                } catch (ReflectiveOperationException | ClassCastException e) {
                    throw new IllegalStateException(
                            "failed to read the \"player\" component of " + command.getClass(), e);
                }
            }
        }
        throw new IllegalStateException(
                "command " + command.getClass().getSimpleName() + " has no \"player\" record component — "
                        + "actorOf cannot determine who is acting, and authorization can't proceed");
    }
}
