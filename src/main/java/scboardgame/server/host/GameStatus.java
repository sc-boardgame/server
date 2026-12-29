package scboardgame.server.host;

import engine.state.BattleSide;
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
 * ExecutionFrame.current()}, {@code PlanningFrame}'s pending queue head, {@code
 * SetupFrame}'s own pending base/z-axis cursor, or {@code BattleFrame}'s acting side — since a
 * sub-frame like {@code BuildFrame}/{@code
 * MobilizeFrame} deliberately doesn't duplicate the enclosing {@code ExecutionFrame.current()} it
 * belongs to (it's found one level further down instead). {@code BattleFrame} <em>is</em> asked, per
 * {@code BattleStep} — see {@link #battlePlayerOf} — because a battle is the one shape where the
 * enclosing {@code ExecutionFrame.current()} is actively <em>wrong</em> for half the battle: it
 * names the attacker throughout, while Steps 2/5/6 belong to whichever side {@code
 * BattleFrame.awaiting} names and Step 9 to whichever side owes the retreat. An open {@code
 * BattleFrame} is therefore <em>authoritative</em>: the scan stops there even when its own answer is
 * "nobody", instead of descending to a frame that would answer wrongly — see {@link
 * #currentPlayerOf} for how a declined question is told apart from an empty answer. Some stack
 * shapes (mid-{@code RegroupingFrame}'s automatic steps, {@code GameOverFrame}) still have no single
 * well-defined "current player" at all, as do four of a battle's own nine steps; {@code
 * currentPlayer} is empty then, by design, rather than guessing.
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

    /**
     * The topmost frame that answers the "whose turn is it" question at all, and its answer —
     * which may itself be "nobody". The distinction matters: a frame that <em>declines</em> the
     * question (no {@link Answer}) is scanned past, a frame that <em>answers</em> it with
     * "nobody" ends the scan. Only {@link #answerOf}'s {@code default} arm — the sub-frames
     * that deliberately don't duplicate their enclosing frame's current player ({@code
     * BuildFrame}/{@code MobilizeFrame}/{@code ResearchFrame}/…) — declines.
     *
     * <p>This is exactly what an open {@code Frame.BattleFrame} needs and could not previously
     * express. Four of a battle's nine steps genuinely have no current player, and answering that
     * with a bare {@code Optional.empty()} used to be indistinguishable from "not my question": the
     * scan walked on past the {@code MobilizeFrame} below and reported the enclosing {@code
     * ExecutionFrame.current()} — the attacker — which is precisely the wrong answer for a step
     * whose outstanding decision may be the defender's.
     *
     * <p>No behaviour changes for the pre-existing arms: {@code ExecutionFrame} always answers with
     * a player, and {@code PlanningFrame}/{@code SetupFrame} are root frames, so an empty answer
     * from either ends the scan either way — they are always the last element.
     */
    private static Optional<PlayerId> currentPlayerOf(PVector<Frame> stack) {
        for (Frame frame : stack) {
            Optional<Answer> answer = answerOf(frame);
            if (answer.isPresent()) {
                return answer.get().player();
            }
        }
        return Optional.empty();
    }

    /** A frame's answer to "whose turn is it", which may be "nobody". */
    private record Answer(Optional<PlayerId> player) {
    }

    /**
     * Whose turn {@code frame} says it is, or empty if this frame kind doesn't answer the question
     * at all and the scan should keep descending. See {@link #currentPlayerOf}.
     */
    private static Optional<Answer> answerOf(Frame frame) {
        return switch (frame) {
            case Frame.ExecutionFrame f -> Optional.of(new Answer(Optional.of(f.current())));
            case Frame.PlanningFrame f -> Optional.of(new Answer(f.pending().stream().findFirst()));
            case Frame.SetupFrame f -> Optional.of(new Answer(f.pendingBaseDecision()
                    .map(Frame.PendingBaseDecision::player)
                    .or(() -> f.pendingZAxisRoutePlacement().stream().findFirst())));
            case Frame.BattleFrame f -> Optional.of(new Answer(battlePlayerOf(f)));
            default -> Optional.empty();
        };
    }

    /**
     * Whose turn it is inside an open {@code Frame.BattleFrame} — a per-{@code BattleStep} answer,
     * because a battle's nine steps genuinely disagree about where the answer lives, and because
     * without this arm the scan falls one level further down onto the enclosing {@code
     * ExecutionFrame.current()} and reports the <em>attacker</em> for the whole battle, defender's
     * turns included.
     *
     * <p><b>⚠ {@code awaiting} is not the answer on its own.</b> {@code
     * BattleApplier.applyBattleStepAdvanced} advances the step via {@code Frame.withStep}, which
     * copies {@code awaiting} verbatim, and nothing ever clears it — the complete set of {@code
     * Event.BattleSideAwaited} emissions is {@code BattleDecider.java:110}, {@code :398} (Step 2),
     * {@code :711} (opening Step 5), {@code :796}/{@code :805} (Step 5 close / Step 6 open) and
     * {@code :1154} (Step 6 handover), none of which is on the path into Step 4 or Step 7. So at
     * Steps 4 and 7 the stored field is <em>stale</em> — left over from whatever step last set it
     * — and the engine gets away with it only because those two steps' own deciders compare
     * against {@code frame.attacker()} directly instead of reading it. Reading it naively here
     * would swap the two sides for exactly those steps.
     *
     * <p>Verified against the engine (rulesEngine {@code src/main/java}), step by step:
     *
     * <ul>
     *   <li><b>Step 1 {@code PLACE_ORDER_TOKEN}</b> — nobody. Transient: {@code
     *       BattleDecider.battleInitEvents} ({@code :105-110}) emits {@code
     *       OrderTokenPlacedInBattle} and {@code BattleStepAdvanced(START_OF_BATTLE_ABILITIES)} in
     *       one event list, so no command is ever accepted while this step is up.
     *   <li><b>Step 2 {@code START_OF_BATTLE_ABILITIES}</b> — {@code awaiting}, and it is
     *       <em>fresh</em> here: both emissions that can set it during Step 2 are on Step 2's own
     *       path ({@code :110} opens awaiting the attacker, {@code :398} hands to the defender),
     *       and all five Step-2 deciders gate through {@code currentAwaitedStep} ({@code :127},
     *       {@code :179}, {@code :238}, {@code :262}, {@code :307}), which rejects with {@code
     *       awaitedPlayer(frame)} ({@code :2711-2713}).
     *   <li><b>Step 3 {@code DRAW_COMBAT_CARDS}</b> — nobody. Transient: {@code
     *       closeStartOfBattleTurn} ({@code :402-405}) advances into it and inlines {@code
     *       drawCombatCardsForBattle}, whose own tail ({@code :472}) advances straight on to Step 4
     *       in the same list.
     *   <li><b>Step 4 {@code ESTABLISH_SKIRMISHES}</b> — the <b>attacker</b>, not {@code awaiting}.
     *       All three of this step's deciders reject anyone else with {@code
     *       Rejection.NotYourTurn(frame.attacker(), …)}: {@code :611}, {@code :674}, {@code :702}.
     *   <li><b>Step 5 {@code ASSIGN_SUPPORT}</b> — {@code awaiting}; {@code :723}/{@code :757}/
     *       {@code :783} all gate through {@code currentAwaitedStep}, and {@code :710-711} sets it
     *       to the attacker as the step opens.
     *   <li><b>Step 6 {@code PLACE_COMBAT_CARDS}</b> — {@code awaiting}; {@code :865}/{@code
     *       :1093}/{@code :1134} gate through {@code currentAwaitedStep}, and {@code :804-805} sets
     *       it as the step opens.
     *   <li><b>Step 7 {@code RESOLVE_SKIRMISHES}</b> — the <b>attacker while no skirmish row is
     *       open, nobody while one is</b>. See below.
     *   <li><b>Step 8 {@code RESOLVE_SPLASH_DAMAGE}</b> — nobody. The actor is {@code
     *       BattleQuery.affectedPlayer} of the current {@code triggeredSplash} head ({@code
     *       :580-581}), a per-command question with no turn behind it.
     *   <li><b>Step 9 {@code RESOLVE_RETREATS}</b> — the side named by {@code pendingRetreat()}
     *       or {@code pendingExcessUnitLoss()},
     *       resolved to its controller exactly as {@code decideRetreat} does ({@code :2366-2367}).
     *       Empty before the obligation exists — {@code autoTransition} ({@code :513-515})
     *       concludes the battle outright when no retreat is owed.
     * </ul>
     *
     * <p><b>Why Step 7 is split.</b> While {@code resolvingSkirmish()} is empty the only command
     * the step offers is {@code Command.ResolveSkirmish}, and it is the attacker's alone —
     * {@code decideResolveSkirmish} rejects any other player with {@code
     * Rejection.NotYourTurn(frame.attacker(), …)} ({@code :1184-1186}) and {@code
     * LegalCommandGenerator.legalResolveSkirmishes} withholds it identically ({@code :1471}). Once
     * a row <em>is</em> open, that same decider refuses to open a second ({@code :1188-1190},
     * {@code Rejection.SkirmishResolutionPending}) and the generator withholds it ({@code :1476}),
     * so the attacker is emphatically <em>not</em> on turn; what is outstanding instead are {@code
     * PendingBattleDecision.SkirmishResolution}'s four set-valued facets, which its own class doc
     * states can be owed by <b>both sides at once</b> ("a cloak-withdrawal pause for one side and a
     * {@code GVF-BG-040} target choice for the other in the very same {@code decide} call"). No
     * scalar {@code PlayerId} can express that, so this reports empty rather than naming a side
     * that may not owe anything — which is also precisely the case the hot-seat bug hit, since a
     * {@code KEY-BG-050} Cancel replacement is submitted with {@code Command.PlaceStandardCard} by
     * whichever side was canceled, defender included.
     */
    private static Optional<PlayerId> battlePlayerOf(Frame.BattleFrame frame) {
        return switch (frame.step()) {
            case PLACE_ORDER_TOKEN, DRAW_COMBAT_CARDS, RESOLVE_SPLASH_DAMAGE -> Optional.empty();
            case START_OF_BATTLE_ABILITIES, ASSIGN_SUPPORT, PLACE_COMBAT_CARDS ->
                    frame.awaiting().map(side -> controllerOf(frame, side));
            case ESTABLISH_SKIRMISHES -> Optional.of(frame.attacker());
            case RESOLVE_SKIRMISHES -> frame.resolvingSkirmish().isPresent()
                    ? Optional.empty()
                    : Optional.of(frame.attacker());
            case RESOLVE_RETREATS -> frame.pendingRetreat()
                    .map(retreat -> controllerOf(frame, retreat.side()))
                    .or(() -> frame.pendingExcessUnitLoss().map(loss -> controllerOf(frame, loss.side())));
        };
    }

    /**
     * {@code side}'s controller in {@code frame} — the same one-line resolution {@code
     * BattleDecider.awaitedPlayer} ({@code :2711-2713}) and {@code decideRetreat} ({@code :2366})
     * each perform inline, the engine having no public helper for it.
     */
    private static PlayerId controllerOf(Frame.BattleFrame frame, BattleSide side) {
        return side == BattleSide.ATTACKER ? frame.attacker() : frame.defender();
    }
}
