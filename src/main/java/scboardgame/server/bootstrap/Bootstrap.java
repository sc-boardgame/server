package scboardgame.server.bootstrap;

import engine.state.GameState;
import engine.state.PlayerId;
import engine.state.Ruleset;
import java.util.List;
import org.pcollections.HashTreePSet;
import org.pcollections.PVector;
import org.pcollections.TreePVector;

/**
 * How the initial {@code GameState} is obtained (architecture.md §9). For S1, the only path wired
 * up is (1) — from scratch, via {@code GameState.newGame} — with a small hardcoded 2-player
 * base-game config: {@code new Ruleset(false, HashTreePSet.empty())} and two fixed {@link
 * PlayerId}s. This is the same seam S6 later drives from {@code POST /admin/bootstrap} (there,
 * the players/ruleset/seed come from the request instead of being hardcoded); the {@link
 * #twoPlayerBaseGame(long)} signature — taking just a seed and returning a {@link Provisioned} —
 * is kept stable so that later wiring is additive, not a rewrite.
 */
public final class Bootstrap {

    /** The fixed two-seat roster S1's hardcoded config uses. */
    public static final PlayerId PLAYER_ONE = new PlayerId("player1");

    public static final PlayerId PLAYER_TWO = new PlayerId("player2");

    private Bootstrap() {
    }

    /**
     * A fresh {@code GameState} for a brand-new two-player base-game (no Brood War, no variants),
     * sitting on {@code Frame.SetupFrame} with nothing minted yet (architecture.md §9) — the same
     * {@code GameState.newGame} the production bootstrap path uses, just with S1's fixed config
     * standing in for what a real {@code POST /admin/bootstrap} request will eventually supply.
     *
     * @param seed the {@code Rng} seed; the only thing that varies between calls, so tests/callers
     *             can ask for a fresh, independent game without any other configuration knob.
     */
    public static Provisioned twoPlayerBaseGame(long seed) {
        PVector<PlayerId> players = TreePVector.from(List.of(PLAYER_ONE, PLAYER_TWO));
        Ruleset ruleset = new Ruleset(false, HashTreePSet.empty());
        GameState state = GameState.newGame(players, ruleset, seed);
        return new Provisioned(state, ruleset, seed, List.of(PLAYER_ONE, PLAYER_TWO));
    }

    /**
     * A fresh {@code GameState} for an <em>arbitrary</em> roster, ruleset and seed — the same {@code
     * GameState.newGame} call {@link #twoPlayerBaseGame(long)} makes, with the hardcoded config
     * replaced by supplied values. This is the seam the class header always anticipated ("the same
     * seam S6 later drives from {@code POST /admin/bootstrap}"), now reached from two directions:
     * that endpoint, and a container configured by {@code SCBG_PLAYERS}/{@code SCBG_RULESET}/{@code
     * SCBG_SEED} ({@link GameConfig}).
     *
     * <p>{@link #twoPlayerBaseGame(long)} deliberately survives rather than becoming a call to this
     * method with the old constants inlined at the call site: it is the documented default an
     * unconfigured server starts from, and every existing test names it.
     *
     * @throws IllegalArgumentException if fewer than two seats are given — {@code GameState.newGame}
     *         has no meaningful single-player form, and failing here names the problem better than
     *         whatever the engine would do with it.
     */
    public static Provisioned fromConfig(List<PlayerId> seats, Ruleset ruleset, long seed) {
        if (seats.size() < 2) {
            throw new IllegalArgumentException(
                    "a game needs at least 2 seats, got " + seats.size() + ": " + seats);
        }
        PVector<PlayerId> players = TreePVector.from(seats);
        GameState state = GameState.newGame(players, ruleset, seed);
        return new Provisioned(state, ruleset, seed, List.copyOf(seats));
    }

    /**
     * The freshly-provisioned {@code state} plus everything needed to re-fold it from scratch
     * later ({@code seats}/{@code ruleset}/{@code seed} — architecture.md §7's re-foldable seed
     * record) — {@code seats} is carried separately from {@code state.flow().turnOrder()} only
     * because a future bootstrap path (a loaded snapshot/journal) may not want to re-derive seats
     * from state at all; for the {@link #twoPlayerBaseGame(long)} path the two always agree.
     */
    public record Provisioned(GameState state, Ruleset ruleset, long seed, List<PlayerId> seats) {
    }
}
