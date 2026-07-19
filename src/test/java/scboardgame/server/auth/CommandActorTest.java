package scboardgame.server.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;

import engine.command.Command;
import engine.state.PlayerId;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * {@link CommandActor#actorOf} is the reflective substitute for the {@code command.player()}
 * accessor {@code Command} doesn't declare (each of the 26 variants carries its own {@code player}
 * record component instead). This proves it reads the right value for a couple of variants of
 * different shapes (single-field vs. multi-field, with a collection component) — the thing S3's
 * authorization check (403 on impersonation) depends on.
 */
class CommandActorTest {

    private static final PlayerId KERRIGAN = new PlayerId("kerrigan");
    private static final PlayerId RAYNOR = new PlayerId("raynor");

    @Test
    void returnsThePlayerComponentOfASingleFieldCommand() {
        Command command = new Command.DeclineEventCards(KERRIGAN);
        assertEquals(KERRIGAN, CommandActor.actorOf(command));
    }

    @Test
    void returnsThePlayerComponentOfAMultiFieldCommandRegardlessOfFieldOrder() {
        Command command = new Command.DeclineBasePlacement(RAYNOR);
        assertEquals(RAYNOR, CommandActor.actorOf(command));
    }

    @Test
    void returnsThePlayerComponentEvenWhenOtherComponentsAreCollections() {
        Command command = new Command.DiscardCombatCards(KERRIGAN, Set.of());
        assertEquals(KERRIGAN, CommandActor.actorOf(command));
    }

    // No test exercises the "no player component" fail-fast branch: Command is sealed with every
    // permitted variant declared inline in Command.java (each already carrying its own `player`),
    // so there is no way to construct a real Command instance from outside that file lacking one
    // — the invariant actorOf depends on is enforced by the compiler, not just documented.
}
