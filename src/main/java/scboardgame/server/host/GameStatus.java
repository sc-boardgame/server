package scboardgame.server.host;

import engine.state.Flow;
import engine.state.Frame;
import engine.state.GameState;
import engine.state.PlayerId;
import java.util.Optional;
import org.pcollections.PVector;

/**
 * A lightweight, derived read: round, phase, and whose turn it (probably) is — architecture.md §8's
 * {@code GET /api/status}. Computed purely from {@code GameState.flow()} every time {@link
 * #of(GameState)} is called; nothing here is ever stored, mirroring the engine's own "read {@code
 * stack}, never cache it" discipline (docs/architecture.md §5 in the engine's own docs).
 *
 * <p><b>Index convention, verified against the engine's own {@code Applier} (not the direction
 * the phase's own engine-surface notes assumed — corrected here):</b> {@code stack.get(0)} is the
 * <em>top</em> of the flow stack — the currently-active frame a sub-frame push/pop (e.g. {@code
 * Frame.BuildFrame}/{@code Frame.MobilizeFrame}) always targets ({@code
 * ExecutionApplier}/{@code BuildApplier}/{@code MobilizeApplier} all read/replace/pop index 0;
 * {@code PlanningApplier.applyExecutionPhaseBegan}'s own Javadoc literally calls {@code with(0,
 * ...)} "replac[ing] the top of the flow stack"). The phase-establishing frame ({@code
 * SetupFrame}/{@code PlanningFrame}/{@code ExecutionFrame}/{@code RegroupingFrame}/{@code
 * GameOverFrame}) is therefore always the <em>last</em> element, since every sub-frame push
 * prepends at 0 and pushes it down; with nothing pushed above it, stack size is 1 and the phase
 * frame sits at both ends at once.
 *
 * <p>{@code round} is {@code Flow.round()} directly. {@code phase} is read off {@code
 * stack.get(stack.size() - 1)}. {@code currentPlayer} is best-effort: it scans the stack from the
 * top (index 0) down for the first frame that actually names a player — {@code
 * ExecutionFrame.current()}, {@code PlanningFrame}'s pending queue head, or {@code
 * SetupFrame}'s own pending base/z-axis cursor — since a sub-frame like {@code BuildFrame}/{@code
 * MobilizeFrame} deliberately doesn't duplicate the enclosing {@code ExecutionFrame.current()} it
 * belongs to (it's found one level further down instead). Some stack shapes (mid-{@code
 * RegroupingFrame}'s automatic steps, {@code BattleFrame}'s two-sided shape, {@code GameOverFrame})
 * have no single well-defined "current player" at all; {@code currentPlayer} is empty then, by
 * design, rather than guessing.
 */
public record GameStatus(int round, Phase phase, Optional<PlayerId> currentPlayer) {

    /** Which of the flow stack's five root-frame shapes is currently open. */
    public enum Phase {
        SETUP, PLANNING, EXECUTION, REGROUPING, GAME_OVER
    }

    public static GameStatus of(GameState state) {
        Flow flow = state.flow();
        PVector<Frame> stack = flow.stack();
        Phase phase = phaseOf(stack.get(stack.size() - 1));
        Optional<PlayerId> currentPlayer = currentPlayerOf(stack);
        return new GameStatus(flow.round(), phase, currentPlayer);
    }

    private static Phase phaseOf(Frame root) {
        return switch (root) {
            case Frame.SetupFrame ignored -> Phase.SETUP;
            case Frame.PlanningFrame ignored -> Phase.PLANNING;
            case Frame.ExecutionFrame ignored -> Phase.EXECUTION;
            case Frame.RegroupingFrame ignored -> Phase.REGROUPING;
            case Frame.GameOverFrame ignored -> Phase.GAME_OVER;
            default -> throw new IllegalStateException(
                    "unexpected root flow frame (not one of Setup/Planning/Execution/Regrouping/GameOver): " + root);
        };
    }

    private static Optional<PlayerId> currentPlayerOf(PVector<Frame> stack) {
        for (int i = 0; i < stack.size(); i++) {
            Optional<PlayerId> player = playerOf(stack.get(i));
            if (player.isPresent()) {
                return player;
            }
        }
        return Optional.empty();
    }

    private static Optional<PlayerId> playerOf(Frame frame) {
        return switch (frame) {
            case Frame.ExecutionFrame f -> Optional.of(f.current());
            case Frame.PlanningFrame f -> f.pending().isEmpty()
                    ? Optional.empty()
                    : Optional.of(f.pending().get(0));
            case Frame.SetupFrame f -> f.pendingBaseDecision()
                    .map(Frame.PendingBaseDecision::player)
                    .or(() -> f.pendingZAxisRoutePlacement().isEmpty()
                            ? Optional.empty()
                            : Optional.of(f.pendingZAxisRoutePlacement().get(0)));
            default -> Optional.empty();
        };
    }
}
