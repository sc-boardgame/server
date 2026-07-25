package scboardgame.server.host;

import engine.Engine;
import engine.ReduceResult;
import engine.command.Command;
import engine.state.PlayerId;
import java.util.List;

/**
 * Shared test-only driving logic (S1 phase doc's "reaching a specific mid-game state: drive there
 * via legalCommands+submit from newGame" — Hurdle 6's recommended default): repeatedly asks {@code
 * Engine.legalCommands} which seat may currently act and picks one command to {@code submit},
 * entirely generically — no knowledge of Setup's specific steps or the round loop's specific order
 * types is baked in here, so this drives against whatever the real catalog/engine offers.
 *
 * <p>The picking heuristic always prefers "close this frame without acting further" commands
 * ({@code PassBuildStep}/{@code PassMobilizeStep}) over anything that would actually build or move
 * a unit, and always prefers resolving a revealed order ({@code ExecuteOrder}) over drawing an
 * Event card. In particular it never issues a {@code MoveUnit}/{@code TransportUnit}/{@code
 * LiftBase} into contested territory — Move Units is optional, so always immediately passing it
 * keeps the driven game combat-free by construction (engine M8's real battle system isn't built
 * yet; only the M7.3 auto-win stub exists, and this driver simply never triggers it).
 */
public final class GameDriver {

    private GameDriver() {
    }

    /**
     * Drives {@code host} from wherever it currently sits through to the next fresh {@code
     * PlanningFrame} that follows at least one full Execution phase and one full Regrouping phase
     * — i.e. from a brand-new game's {@code SetupFrame}, this reaches the end of Setup and one
     * complete no-combat round. Every command submitted is first proven to be one {@code
     * verificationEngine.reduce} would itself accept, against the exact same snapshot {@code
     * host.legalCommands} was computed from (a read-only check, never routed through {@code
     * host.submit} — so it can never perturb the host's own real state).
     *
     * @return how many commands were submitted to reach that point.
     */
    public static int driveOneFullRound(GameHost host, Engine verificationEngine, List<PlayerId> seats) {
        boolean sawExecution = false;
        boolean sawRegrouping = false;
        int submitted = 0;
        int guard = 50_000;

        while (guard-- > 0) {
            GameStatus status = host.status();
            if (status.phase() == GameStatus.Phase.PLANNING && sawExecution && sawRegrouping) {
                return submitted;
            }
            if (status.phase() == GameStatus.Phase.EXECUTION) {
                sawExecution = true;
            }
            if (status.phase() == GameStatus.Phase.REGROUPING) {
                sawRegrouping = true;
            }
            if (status.phase() == GameStatus.Phase.GAME_OVER) {
                // A real Normal/Elimination Victory can legitimately fire before a full round
                // closes (e.g. a conquest-point threshold crossed at Regrouping's own Step 5/6 —
                // RuleId.WIN_BG_020) for some seeds/galaxy layouts, even with no combat ever
                // triggered. That's a genuine, correctly-reached terminal state (every command is
                // refused once Frame.GameOverFrame is up — Rejection.GameOver), not a stuck drive,
                // so callers that only care about pipeline correctness (not "did a full clean
                // round happen") can treat this as done too.
                return submitted;
            }

            PlayerId actor = null;
            List<Command> offered = null;
            for (PlayerId seat : seats) {
                List<Command> candidates = host.legalCommands(seat);
                if (!candidates.isEmpty()) {
                    actor = seat;
                    offered = candidates;
                    break;
                }
            }
            if (actor == null) {
                throw new IllegalStateException("stuck: no seat has any legal command at " + status);
            }

            // The engine's own accept/offer invariant (docs/architecture.md's engine docs §3):
            // every command legalCommands offers must be one reduce would accept. Checked against
            // a read-only reduce call, never through host.submit.
            for (Command candidate : offered) {
                ReduceResult check = verificationEngine.reduce(host.currentState(), candidate);
                if (!(check instanceof ReduceResult.Reduced)) {
                    throw new AssertionError(
                            "legalCommands offered a command reduce would refuse: " + candidate + " -> " + check);
                }
            }

            Command chosen = pick(offered);
            GameHost.SubmitResult result = host.submit(actor, chosen);
            if (!(result instanceof GameHost.Accepted)) {
                throw new AssertionError("a command drawn from legalCommands was refused on submit: "
                        + chosen + " -> " + result);
            }
            submitted++;
        }
        throw new IllegalStateException("didn't reach a fresh PlanningFrame within the iteration guard");
    }

    /**
     * Public so other test packages can reuse the same heuristic — {@code host}'s own concurrency
     * and read-consistency tests, and (persistence P2) the {@code persistence} package's
     * database-backed journal tests, which drive real games through {@code GameHost} exactly the
     * way {@code DurableJournalTest} does. Widened from package-private for that reason alone; the
     * heuristic itself is unchanged.
     */
    public static Command pick(List<Command> offered) {
        for (Command c : offered) {
            if (c instanceof Command.PassBuildStep) {
                return c;
            }
        }
        for (Command c : offered) {
            if (c instanceof Command.PassMobilizeStep) {
                return c;
            }
        }
        for (Command c : offered) {
            if (c instanceof Command.ExecuteOrder) {
                return c;
            }
        }
        for (Command c : offered) {
            if (c instanceof Command.DeclineEventCards) {
                return c;
            }
        }
        for (Command c : offered) {
            if (c instanceof Command.DeclineBasePlacement) {
                return c;
            }
        }
        for (Command c : offered) {
            if (isProgressCommand(c)) {
                return c;
            }
        }
        return offered.get(0);
    }

    /** Excludes voluntary destruction, the Event-card option, and any Move/Transport/Liftoff into contested space. */
    private static boolean isProgressCommand(Command c) {
        return !(c instanceof Command.DestroyUnit)
                && !(c instanceof Command.DestroyBase)
                && !(c instanceof Command.DestroyTransport)
                && !(c instanceof Command.TakeEventCardOption)
                && !(c instanceof Command.PlayEventCard)
                && !(c instanceof Command.MoveUnit)
                && !(c instanceof Command.TransportUnit)
                && !(c instanceof Command.LiftBase);
    }
}
