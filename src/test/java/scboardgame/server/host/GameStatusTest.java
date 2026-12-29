package scboardgame.server.host;

import static org.junit.jupiter.api.Assertions.assertEquals;

import engine.catalog.UnitDefId;
import engine.state.BattleSide;
import engine.state.BattleStep;
import engine.state.Flow;
import engine.state.Frame;
import engine.state.GameState;
import engine.state.OrderId;
import engine.state.OrderType;
import engine.state.PendingBattleDecision;
import engine.state.PlanetId;
import engine.state.PlayerId;
import engine.state.Skirmish;
import engine.state.UnitId;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.pcollections.HashTreePSet;
import org.pcollections.PVector;
import org.pcollections.TreePVector;
import scboardgame.server.bootstrap.Bootstrap;

/**
 * {@link GameStatus#currentPlayer()} across the nine {@code BattleStep}s (architecture.md §8's
 * {@code GET /api/status}).
 *
 * <p>Regression guard for a real defect: {@code playerOf} had no {@code Frame.BattleFrame} arm at
 * all, so the top-down scan fell through {@code BattleFrame} <em>and</em> {@code MobilizeFrame} onto
 * the enclosing {@code ExecutionFrame.current()} and reported the <b>attacker</b> for the entire
 * battle — every step, both sides. A hot-seat client that trusts {@code currentPlayer} therefore
 * yanked the active seat back to the attacker on every command the defender submitted mid-battle.
 * Every case below is asserted against the real stack shape a battle produces ({@code
 * [BattleFrame, MobilizeFrame, ExecutionFrame]} — {@code BattleApplier.applyOrderTokenPlacedInBattle}
 * pushes with {@code stack.plus(0, …)}), so a regression to the old fall-through would surface as
 * "attacker" wherever the defender or nobody is expected.
 *
 * <p>The {@code ExecutionFrame} underneath deliberately names the <b>defender</b> as {@code
 * current()} in the "attacker acts" cases and the <b>attacker</b> in the "defender acts" cases, so
 * no assertion here can pass by accidentally reading the wrong frame.
 *
 * <p>These are hand-built frames rather than a driven game: {@code GameDriver} never issues a move
 * into contested territory, so no drive from {@code newGame} reaches a {@code BattleFrame} at all,
 * let alone all nine of its steps with the specific {@code awaiting}/{@code pending} shapes each
 * arm turns on.
 */
class GameStatusTest {

    private static final PlayerId ATTACKER = Bootstrap.PLAYER_ONE;

    private static final PlayerId DEFENDER = Bootstrap.PLAYER_TWO;

    private static final OrderId ORDER = new OrderId(ATTACKER, OrderType.MOBILIZE, false, 0);

    private static final PlanetId PLANET = new PlanetId("char");

    // --- The four steps with no single current player ---------------------------------------

    @Test
    void theTwoTransientStepsNameNobody() {
        // Step 1: BattleDecider.battleInitEvents (:105-110) emits OrderTokenPlacedInBattle and
        // BattleStepAdvanced(START_OF_BATTLE_ABILITIES) in one list; Step 3: closeStartOfBattleTurn
        // (:402-405) inlines the draw, whose own tail (:472) advances to Step 4 in the same list.
        // Neither is ever observable between commands, and neither has an actor if it were.
        assertNoCurrentPlayer(battle(BattleStep.PLACE_ORDER_TOKEN));
        assertNoCurrentPlayer(battle(BattleStep.DRAW_COMBAT_CARDS));
    }

    @Test
    void splashDamageNamesNobodyBecauseItsActorIsPerCasualtyNotPerTurn() {
        // Step 8's actor is BattleQuery.affectedPlayer of the triggeredSplash head
        // (BattleDecider.java:580-581) — a per-command question with no turn behind it.
        assertNoCurrentPlayer(battle(BattleStep.RESOLVE_SPLASH_DAMAGE));
    }

    @Test
    void anUnopenedRetreatStepNamesNobody() {
        // BattleDecider.autoTransition (:513-515) concludes the battle outright when RESOLVE_RETREATS
        // is reached with no pendingRetreat, so "Step 9, nothing owed" is a real, if brief, shape.
        assertNoCurrentPlayer(battle(BattleStep.RESOLVE_RETREATS));
    }

    // --- The steps that read `awaiting` (2, 5, 6) -------------------------------------------

    @Test
    void theThreeAwaitingStepsFollowAwaitingToEitherSide() {
        // BattleDecider gates all of Step 2 (:127/:179/:238/:262/:307), Step 5 (:723/:757/:783) and
        // Step 6 (:865/:1093/:1134) through currentAwaitedStep, which rejects with
        // awaitedPlayer(frame) (:2711-2713) — exactly the resolution asserted here. `awaiting` is
        // FRESH at all three: it is set on each step's own opening path (:110/:398, :710-711,
        // :804-805, :1154).
        for (BattleStep step : List.of(
                BattleStep.START_OF_BATTLE_ABILITIES, BattleStep.ASSIGN_SUPPORT, BattleStep.PLACE_COMBAT_CARDS)) {
            assertEquals(
                    Optional.of(ATTACKER),
                    currentPlayer(battle(step).withAwaiting(Optional.of(BattleSide.ATTACKER)), DEFENDER),
                    step + " awaiting ATTACKER must name the attacker");
            assertEquals(
                    Optional.of(DEFENDER),
                    currentPlayer(battle(step).withAwaiting(Optional.of(BattleSide.DEFENDER)), ATTACKER),
                    step + " awaiting DEFENDER must name the defender — the case the old fall-through got wrong");
        }
    }

    // --- The two steps where `awaiting` is STALE and must not be read (4, 7) -----------------

    @Test
    void establishSkirmishesNamesTheAttackerEvenWhenAwaitingSaysDefender() {
        // Step 4 is the attacker's alone (Rejection.NotYourTurn(frame.attacker(), …) at
        // BattleDecider.java:611, :674 and :702). No BattleSideAwaited is emitted on entry — the
        // complete emission list is :110, :398, :711, :796, :805, :1154 — and Frame.withStep
        // (:385-389) copies `awaiting` verbatim, so the DEFENDER left below is exactly the stale
        // value a real battle carries in from Step 2. Reading it would name the wrong side.
        Frame.BattleFrame frame = battle(BattleStep.ESTABLISH_SKIRMISHES)
                .withAwaiting(Optional.of(BattleSide.DEFENDER));

        assertEquals(Optional.of(ATTACKER), currentPlayer(frame, DEFENDER));
    }

    @Test
    void resolveSkirmishesNamesTheAttackerWhileNoRowIsOpenEvenWhenAwaitingSaysDefender() {
        // decideResolveSkirmish rejects anyone but frame.attacker() (:1184-1186) and
        // LegalCommandGenerator.legalResolveSkirmishes withholds the command identically (:1471).
        // `awaiting` is stale here for the same reason as Step 4.
        Frame.BattleFrame frame = battle(BattleStep.RESOLVE_SKIRMISHES)
                .withAwaiting(Optional.of(BattleSide.DEFENDER))
                .withSkirmishes(TreePVector.singleton(skirmish()));

        assertEquals(Optional.of(ATTACKER), currentPlayer(frame, DEFENDER));
    }

    @Test
    void resolveSkirmishesNamesNobodyWhileASkirmishRowIsOpen() {
        // Once resolvingSkirmish() is present the attacker is emphatically NOT on turn: the same
        // decider refuses to open a second row (:1188-1190) and the generator withholds it (:1476).
        // What is outstanding instead are SkirmishResolution's four set-valued facets, which its own
        // class doc says can be owed by BOTH sides at once — no scalar PlayerId can express that.
        Frame.BattleFrame frame = battle(BattleStep.RESOLVE_SKIRMISHES)
                .withSkirmishes(TreePVector.singleton(skirmish()))
                .withPending(Optional.of(PendingBattleDecision.SkirmishResolution.beginning(0)));

        assertNoCurrentPlayer(frame);
    }

    @Test
    void aCancelReplacementOwedByTheDefenderDoesNotReportTheAttacker() {
        // The exact shape the hot-seat defect was reproduced on: a KEY-BG-050 Cancel replacement is
        // submitted with Command.PlaceStandardCard by whichever side was canceled (BattleDecider
        // .currentCardPlacementContext, :2680-2690), defender included — while the old code reported
        // the attacker, so every such placement bounced the active seat back to the attacker.
        Frame.BattleFrame frame = battle(BattleStep.RESOLVE_SKIRMISHES)
                .withSkirmishes(TreePVector.singleton(skirmish()))
                .withPending(Optional.of(PendingBattleDecision.SkirmishResolution.beginning(0)
                        .withAwaitingCancelReplacement(HashTreePSet.singleton(BattleSide.DEFENDER))));

        assertNoCurrentPlayer(frame);
    }

    // --- Step 9 -----------------------------------------------------------------------------

    @Test
    void retreatsNameWhicheverSideOwesTheRetreat() {
        // decideRetreat resolves pending.side() to its controller the same way (:2366-2367).
        assertEquals(
                Optional.of(ATTACKER),
                currentPlayer(retreating(BattleSide.ATTACKER), DEFENDER),
                "an attacker retreat (BTL-BG-260/290, the common case) must name the attacker");
        assertEquals(
                Optional.of(DEFENDER),
                currentPlayer(retreating(BattleSide.DEFENDER), ATTACKER),
                "a defender retreat must name the defender, not the enclosing ExecutionFrame.current()");
    }

    @Test
    void excessUnitLossNamesTheSideThatMustChoose() {
        Frame.BattleFrame frame = battle(BattleStep.RESOLVE_RETREATS)
                .withPending(Optional.of(new PendingBattleDecision.ExcessUnitLoss(BattleSide.ATTACKER, 1)));

        assertEquals(Optional.of(ATTACKER), currentPlayer(frame, DEFENDER));
    }

    // --- The scan itself --------------------------------------------------------------------

    @Test
    void aBattleFrameIsConsultedAheadOfTheExecutionFrameUnderneathAndTheStatusStaysExecution() {
        // The whole point of the arm: BattleFrame sits at index 0, so currentPlayerOf must stop
        // there rather than falling through MobilizeFrame onto ExecutionFrame.current(). `phase`
        // still comes off the LAST element and must be unaffected.
        GameStatus status = GameStatus.of(stateWithBattle(
                battle(BattleStep.PLACE_COMBAT_CARDS).withAwaiting(Optional.of(BattleSide.DEFENDER)), ATTACKER));

        assertEquals(GameStatus.Phase.EXECUTION, status.phase());
        assertEquals(Optional.of(DEFENDER), status.currentPlayer());
    }

    @Test
    void anOrdinarySubFrameStillDescendsToTheExecutionFrameUnderneath() {
        // The other half of the scan contract: a MobilizeFrame with no battle above it *declines*
        // the question rather than answering "nobody", so the scan must still fall through to
        // ExecutionFrame.current() exactly as it always did.
        GameState state = stateWithStack(
                new Frame.MobilizeFrame(ORDER, PLANET),
                new Frame.ExecutionFrame(DEFENDER, Optional.of(ORDER)));

        assertEquals(Optional.of(DEFENDER), GameStatus.of(state).currentPlayer());
        assertEquals(GameStatus.Phase.EXECUTION, GameStatus.of(state).phase());
    }

    @Test
    void everyBattleStepIsHandledWithoutThrowing() {
        // The arm switches exhaustively over BattleStep, so a step added to the engine breaks
        // compilation rather than silently falling through — this pins that every current value is
        // reachable and total in practice too.
        for (BattleStep step : BattleStep.values()) {
            BattleStep current = step;
            Executable call = () -> GameStatus.of(stateWithBattle(battle(current), ATTACKER));
            org.junit.jupiter.api.Assertions.assertDoesNotThrow(call, current.toString());
        }
    }

    // --- Fixtures ---------------------------------------------------------------------------

    /** A fresh {@code BattleFrame} at {@code step} — every optional/collection field empty. */
    private static Frame.BattleFrame battle(BattleStep step) {
        return new Frame.BattleFrame(step, ORDER, PLANET, 0, ATTACKER, DEFENDER);
    }

    /** {@code BattleStep.RESOLVE_RETREATS} with a one-unit retreat owed by {@code side}. */
    private static Frame.BattleFrame retreating(BattleSide side) {
        return battle(BattleStep.RESOLVE_RETREATS)
                .withPending(Optional.of(new PendingBattleDecision.Retreat(side, 1)));
    }

    private static Skirmish skirmish() {
        return new Skirmish(
                new UnitId(ATTACKER, new UnitDefId("marine"), 0),
                new UnitId(DEFENDER, new UnitDefId("zergling"), 0));
    }

    /**
     * {@code GameStatus.of}'s answer for {@code frame} pushed above the real {@code
     * [MobilizeFrame, ExecutionFrame]} shape a battle always sits on, with {@code executionCurrent}
     * as the enclosing {@code ExecutionFrame.current()} — pass the side the assertion does
     * <em>not</em> expect, so a fall-through can never be mistaken for a pass.
     */
    private static Optional<PlayerId> currentPlayer(Frame.BattleFrame frame, PlayerId executionCurrent) {
        return GameStatus.of(stateWithBattle(frame, executionCurrent)).currentPlayer();
    }

    private static void assertNoCurrentPlayer(Frame.BattleFrame frame) {
        assertEquals(
                Optional.empty(),
                currentPlayer(frame, ATTACKER),
                frame.step() + " has no single current player; naming one is a guess");
        assertEquals(
                Optional.empty(),
                currentPlayer(frame, DEFENDER),
                frame.step() + " must not inherit the enclosing ExecutionFrame.current() either");
    }

    /**
     * A {@code GameState} whose flow stack is exactly the shape a live battle produces — {@code
     * [BattleFrame, MobilizeFrame, ExecutionFrame]}, top-first ({@code
     * BattleApplier.applyOrderTokenPlacedInBattle} pushes with {@code stack.plus(0, …)}; {@code
     * MobilizeApplier} pushed the {@code MobilizeFrame} the same way). Every entity map is left as
     * {@code GameState.newGame} minted it: {@code GameStatus} reads {@code flow()} and nothing else.
     */
    private static GameState stateWithBattle(Frame.BattleFrame frame, PlayerId executionCurrent) {
        return stateWithStack(
                frame,
                new Frame.MobilizeFrame(ORDER, PLANET),
                new Frame.ExecutionFrame(executionCurrent, Optional.of(ORDER)));
    }

    /**
     * A {@code GameState} whose flow stack is exactly {@code framesTopFirst}, index 0 first — the
     * engine's own convention ({@code stack.get(0)} is the top; the phase-establishing frame is
     * last). Every entity map is left as {@code GameState.newGame} minted it: {@code GameStatus}
     * reads {@code flow()} and nothing else.
     *
     * <p>⚠ This enumerates every {@code GameState} component by hand, so an engine that GAINS one
     * breaks this line — which is the intent, not an annoyance: it is a compile-time drift alarm,
     * and it is how {@code installations} and {@code guardTokens} (both added since this file was
     * last touched) were found, and again {@code conquestPointTokens} (BW10.12 Tactical Mastery) and
     * {@code transportImmunity} (BW11 Stage III Leadership). {@code GameState} publishes no wither, so there is nothing shorter
     * to write; if it ever does, use it and this note goes away.
     */
    private static GameState stateWithStack(Frame... framesTopFirst) {
        GameState base = Bootstrap.twoPlayerBaseGame(1L).state();
        PVector<Frame> stack = TreePVector.from(List.of(framesTopFirst));
        Flow flow = base.flow();
        return new GameState(
                new Flow(flow.round(), flow.firstPlayer(), flow.turnOrder(), stack),
                base.rng(),
                base.ruleset(),
                base.players(),
                base.planets(),
                base.routes(),
                base.units(),
                base.orders(),
                base.orderStacks(),
                base.bases(),
                base.installations(),
                base.transports(),
                base.resourceCards(),
                base.eventCards(),
                base.eventDeck(),
                base.guardTokens(),
                base.conquestPointTokens(),
                base.transportImmunity(),
                base.scenarioItems(),
                base.forfeited(),
                base.undoPoints());
    }
}
