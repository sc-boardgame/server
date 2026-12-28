package scboardgame.server.clock;

import engine.catalog.Catalog;
import engine.catalog.CatalogFixtures;
import engine.state.GameState;
import engine.state.PlayerId;
import engine.state.Ruleset;
import engine.state.Variant;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.stream.IntStream;
import org.pcollections.HashTreePSet;
import org.pcollections.TreePVector;
import scboardgame.server.host.GameHost;
import scboardgame.server.host.GameStatus;
import scboardgame.server.host.InMemoryJournal;
import scboardgame.server.host.Journal;
import scboardgame.server.host.Subscriber;

/** A game with clocks whose time only passes when a test says so. */
final class Table implements AutoCloseable {

    static final Instant START = Instant.parse("2026-12-28T10:00:00Z");
    static final Duration LIMIT = Duration.ofSeconds(60);
    static final TurnTimer TIMER = new TurnTimer(LIMIT, 1, 3, 2);

    final List<PlayerId> players;
    final Journal.Seed seed;
    final GameHost host;
    final GameClocks clocks;
    final Set<PlayerId> ais = new HashSet<>();
    final List<ClockSnapshot> published = new ArrayList<>();
    private final RandomMoves moves;
    private Instant now = START;

    Table(int players, long seed, ClockConfig config, boolean broodWar, Variant... variants) {
        this.players = IntStream.rangeClosed(1, players).mapToObj(i -> new PlayerId("player" + i)).toList();
        this.seed = new Journal.Seed(TreePVector.from(this.players),
                new Ruleset(broodWar, HashTreePSet.from(List.of(variants))), seed);
        Catalog catalog = CatalogFixtures.m1Stub();
        host = new GameHost(catalog, GameState.newGame(this.seed.players(), this.seed.ruleset(), seed),
                new InMemoryJournal(this.seed));
        clocks = new GameClocks(host, this.players, config, ais::contains, new Random(seed), new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now;
            }
        }, published::add);
        moves = new RandomMoves(host, new Random(seed + 1));
    }

    /** A two-player base game with the turn timer, everybody seated. */
    static Table seated(int players) {
        Table table = new Table(players, 4242L, new ClockConfig(Optional.empty(), Optional.of(TIMER)), false);
        table.sitDown();
        return table;
    }

    void sitDown() {
        players.forEach(player -> clocks.greet(new Subscriber(player)));
        clocks.tick();
    }

    void pass(Duration time) {
        now = now.plus(time);
        clocks.tick();
    }

    ClockSnapshot.Seat seat(PlayerId player) {
        return clocks.snapshot().seats().stream().filter(seat -> seat.player().equals(player)).findFirst().orElseThrow();
    }

    /** The seats the game waits for. */
    List<PlayerId> toMove() {
        return players.stream().filter(player -> RandomMoves.toMove(host.legalCommands(player))).toList();
    }

    /** One move of a player who is there. */
    void move(PlayerId player) {
        if (!moves.play(player, RandomMoves.PATIENCE)) {
            throw new AssertionError(player + " has no move");
        }
        clocks.present(player);
        clocks.tick();
    }

    /** Plays for everybody until the game waits for {@code player} alone. */
    void until(PlayerId player) {
        while (!toMove().equals(List.of(player))) {
            move(toMove().stream().filter(other -> !other.equals(player)).findFirst().orElseThrow());
        }
    }

    /** Lets {@code absent} run out of time until the others vote; everybody else keeps moving. */
    void untilVoteAbout(PlayerId absent) {
        for (int i = 0; i < 20_000 && clocks.snapshot().vote().isEmpty(); i++) {
            Optional<PlayerId> present = toMove().stream().filter(player -> !player.equals(absent)).findFirst();
            if (present.isPresent()) {
                move(present.get());
            } else {
                pass(clocks.snapshot().seats().stream().anyMatch(ClockSnapshot.Seat::random) ? GameClocks.PACE : LIMIT);
            }
        }
        if (clocks.snapshot().vote().isEmpty()) {
            throw new AssertionError("no vote; " + host.status());
        }
    }

    boolean over() {
        return host.status().phase() == GameStatus.Phase.GAME_OVER;
    }

    @Override
    public void close() {
        clocks.close();
        host.close();
    }
}
