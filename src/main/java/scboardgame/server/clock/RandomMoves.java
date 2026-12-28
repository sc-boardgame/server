package scboardgame.server.clock;

import engine.command.Command;
import engine.state.Frame;
import engine.state.GameState;
import engine.state.PlayerId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.random.RandomGenerator;
import scboardgame.server.auth.CommandActor;
import scboardgame.server.host.GameHost;

/** The moves the server makes for a seat nobody plays. */
final class RandomMoves {

    /** From this many moves in one turn on, whatever ends a step is preferred, so that every turn ends. */
    static final int PATIENCE = 40;

    private final GameHost host;
    private final RandomGenerator random;

    RandomMoves(GameHost host, RandomGenerator random) {
        this.host = host;
        this.random = random;
    }

    /** Whether the game waits for a seat with these commands. Destroying one's own pieces is always optional. */
    static boolean toMove(List<Command> legal) {
        return legal.stream().anyMatch(command -> !destroys(command));
    }

    /** Makes one random move; false if the seat has none that is accepted. */
    boolean play(PlayerId seat, int madeThisTurn) {
        List<Command> open = new ArrayList<>(host.legalCommands(seat).stream().filter(command -> !destroys(command)).toList());
        while (!open.isEmpty()) {
            Command command = pick(open, madeThisTurn);
            if (host.submit(seat, command) instanceof GameHost.Accepted) {
                return true;
            }
            open.remove(command);
        }
        return false;
    }

    /** A random kind first, then one of that kind: otherwise the many ways to move a unit would bury "done". */
    private Command pick(List<Command> open, int madeThisTurn) {
        List<Command> from = open;
        if (madeThisTurn >= PATIENCE) {
            from = narrowed(from, open.stream().filter(RandomMoves::ends).toList());
        }
        from = narrowed(from, from.stream().filter(command -> !undoes(command)).toList());
        List<? extends Class<?>> kinds = from.stream().map(Object::getClass).distinct().toList();
        Class<?> kind = kinds.get(random.nextInt(kinds.size()));
        List<Command> ofKind = from.stream().filter(kind::isInstance).toList();
        return ofKind.get(random.nextInt(ofKind.size()));
    }

    private static List<Command> narrowed(List<Command> all, List<Command> some) {
        return some.isEmpty() ? all : some;
    }

    /**
     * Destroys the next piece of a seat that was voted out, which {@code UNIT-BG-070} allows at the
     * start of its Execution turn. Without bases and units the seat is eliminated by the rules
     * ({@code WIN-BG-090}), so a replay needs to know nothing about it.
     */
    boolean destroyNext(PlayerId seat) {
        if (!startsTurn(host.currentState(), seat)) {
            return false;
        }
        // Only its own pieces: in Trump Card a seat can decide for another player.
        Optional<Command> next = host.legalCommands(seat).stream()
                .filter(command -> destroys(command) && CommandActor.actorOf(command).equals(seat))
                .findFirst();
        return next.isPresent() && host.submit(seat, next.get()) instanceof GameHost.Accepted;
    }

    private static boolean startsTurn(GameState state, PlayerId seat) {
        return state.flow().stack().size() == 1
                && state.flow().stack().get(0) instanceof Frame.ExecutionFrame turn
                && turn.current().equals(seat) && turn.revealed().isEmpty();
    }

    private static boolean destroys(Command command) {
        return command instanceof Command.DestroyUnit || command instanceof Command.DestroyBase
                || command instanceof Command.DestroyTransport;
    }

    private static boolean undoes(Command command) {
        return command instanceof Command.UnpairSkirmish || command instanceof Command.UnassignSupport
                || command instanceof Command.UnplaceCombatCard;
    }

    private static boolean ends(Command command) {
        String kind = command.getClass().getSimpleName();
        return kind.startsWith("Pass") || kind.startsWith("Decline") || kind.startsWith("Confirm");
    }
}
