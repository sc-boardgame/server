package scboardgame.server.clock;

import engine.command.Command;
import engine.event.Event;
import engine.query.VariantQuery;
import engine.query.WinQuery;
import engine.state.GameState;
import engine.state.Player;
import engine.state.PlayerId;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.random.RandomGenerator;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import scboardgame.server.auth.CommandActor;
import scboardgame.server.clock.ClockSnapshot.By;
import scboardgame.server.host.GameHost;
import scboardgame.server.host.GameStatus;
import scboardgame.server.host.Journal;
import scboardgame.server.host.Subscriber;

/**
 * The time limits of one game.
 *
 * <p><b>Game timer.</b> At its end the server takes no more commands. Nobody is declared the winner.
 *
 * <p><b>Turn timer.</b> A seat's clock runs while the game waits for that seat, and is full again with
 * every new turn, order placement and battle step. At zero an extension refills it; without one the
 * server makes random moves until the game waits for somebody else. After {@link #STRIKES} such turns
 * in a row without a sign of the player, the other players vote: an AI takes the seat, or it
 * forfeits. All clocks stand still during the vote. AIs play by the same clock, but nobody votes about them.
 *
 * <p><b>Forfeits.</b> With or without a limit, the server makes the last decisions a player who gave
 * up still owes, and once only AIs are left it ends the game: they forfeit too, those behind first. An
 * AI that wants to give up before that needs its opponents' consent ({@link ForfeitOffers}).
 *
 * <p>The clocks are held in memory only: a restart of the server fills them and ends every vote. Every
 * move made here is an ordinary command, so a replay shows it like any other.
 */
public final class GameClocks implements AutoCloseable {

    /** Turns in a row the server plays for a silent player before the others vote. */
    static final int STRIKES = 3;

    static final Duration VOTE = Duration.ofMinutes(2);

    /** What the AI that takes over a seat has at least to get there; its program is only started then. */
    static final Duration ARRIVAL = Duration.ofMinutes(5);

    /** What a seat has at least when the game comes back to it within the same turn. */
    static final Duration FLOOR = Duration.ofSeconds(30);

    /** The clocks start once everybody was there, and this long after the first player at the latest. */
    static final Duration GATHERING = Duration.ofMinutes(5);

    /** Between two random moves, so that the others can follow them. */
    static final Duration PACE = Duration.ofMillis(400);

    private static final long TICK_MILLIS = 200;
    private static final Logger LOG = LoggerFactory.getLogger(GameClocks.class);

    /** What the players voted for. */
    public enum Choice {
        AI, REMOVE
    }

    /** One player's vote, with the provider whose saved API key they offer for the AI. */
    private record Ballot(Choice choice, Optional<String> key) {
    }

    /** The key a player offered for the AI that takes over a seat. */
    public record Offer(PlayerId from, String provider) {
    }

    private static final class Seat {
        private final PlayerId player;
        private boolean seen;
        /** Voted out. The seat forfeits at the next tick. */
        private boolean votedOut;
        /** An AI whose opponents let it give up. The seat forfeits at the next tick. */
        private boolean released;
        private boolean replaced;
        private Optional<Offer> offer = Optional.empty();
        private By by = By.HUMAN;
        private boolean toMove;
        private Duration left;
        private int extensions;
        private int turns;
        private boolean random;
        private int moves;
        private boolean helped;
        private int strikes;
        /** Showed up while the server was moving for them, so this turn is no strike. */
        private boolean here;
        /** Nobody is left to vote, so the game waits for the player after all. */
        private boolean waiting;

        private Seat(PlayerId player, Duration limit, int extensions) {
            this.player = player;
            this.left = limit;
            this.extensions = extensions;
        }
    }

    private static final class Vote {
        private final Seat about;
        private final List<PlayerId> voters;
        private final Map<PlayerId, Ballot> ballots = new LinkedHashMap<>();
        private Duration left = VOTE;

        private Vote(Seat about, List<PlayerId> voters) {
            this.about = about;
            this.voters = new ArrayList<>(voters);
        }
    }

    private final GameHost host;
    private final ClockConfig config;
    private final Predicate<PlayerId> ai;
    private final RandomMoves moves;
    private final Clock clock;
    private final Consumer<ClockSnapshot> everyone;
    private final Map<PlayerId, Seat> seats = new LinkedHashMap<>();
    private final ScheduledExecutorService ticker;

    private Instant last;
    private Duration gathering = GATHERING;
    private boolean started;
    private boolean timeUp;
    private boolean over;
    /** Up to which event the journal was read. */
    private long read;
    /** Up to which event {@link #waitsFor} is right, and up to which it was made use of. */
    private long seen = -1;
    private long understood = -1;
    private Set<PlayerId> waitsFor = Set.of();
    private Optional<Seat> turnOf = Optional.empty();
    /** Who took a move back and has made none since that is there to stay. */
    private Optional<Seat> undoing = Optional.empty();
    private Instant nextMove = Instant.MIN;
    private Vote vote;
    private final ForfeitOffers offers = new ForfeitOffers();
    private final Turns turns;
    /** Whether there is something to show in a game without limits, too. */
    private boolean asked;
    private boolean changed;

    /**
     * @param ai       whether an AI holds a seat right now
     * @param everyone gets the clocks after every change; never while nothing but time passes
     */
    public GameClocks(GameHost host, List<PlayerId> players, ClockConfig config, Predicate<PlayerId> ai,
                      RandomGenerator random, Clock clock, Consumer<ClockSnapshot> everyone) {
        this.host = host;
        this.config = config;
        this.ai = ai;
        this.moves = new RandomMoves(host, random);
        this.turns = new Turns(host, players);
        this.clock = clock;
        this.everyone = everyone;
        this.last = clock.instant();
        this.read = host.watermark();
        // A resumed game doesn't wait for everybody to come back at once.
        this.started = read > 0;
        for (PlayerId player : players) {
            seats.put(player, new Seat(player, config.turnTimer().map(TurnTimer::limit).orElse(Duration.ZERO),
                    config.turnTimer().map(TurnTimer::start).orElse(0)));
        }
        GameStatus status = host.status();
        if (status.phase() == GameStatus.Phase.EXECUTION) {
            turnOf = status.currentPlayer().map(seats::get);
        }
        this.ticker = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "game-clocks");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** Lets the time pass. */
    public void start() {
        ticker.scheduleWithFixedDelay(this::tickSafely, TICK_MILLIS, TICK_MILLIS, TimeUnit.MILLISECONDS);
    }

    @Override
    public void close() {
        ticker.shutdownNow();
    }

    private void tickSafely() {
        try {
            tick();
        } catch (RuntimeException e) {
            // A scheduler drops a task that throws once, and the clocks would stand still for good.
            LOG.error("the game's clocks failed; trying again", e);
        }
    }

    /** Only one thread calls this. What takes long, looking for legal moves, happens outside the lock. */
    void tick() {
        look();
        timePasses().ifPresent(this::moveFor);
    }

    /** Lets the time since the last call pass, and returns the seat the server has to make a move for. */
    private synchronized Optional<Seat> timePasses() {
        Instant now = clock.instant();
        Duration passed = Duration.between(last, now);
        last = now;
        if (timeUp || over) {
            return Optional.empty();
        }
        if (host.status().phase() == GameStatus.Phase.GAME_OVER) {
            over = true;
            vote = null;
            publish();
            return Optional.empty();
        }
        if (config.gameEndsAt().filter(end -> !now.isBefore(end)).isPresent()) {
            timeUp = true;
            vote = null;
            publish();
            return Optional.empty();
        }
        noticeOwners();
        settleOffers();
        if (config.turnTimer().isPresent()) {
            readGame();
            runClocks(passed);
        }
        Optional<Seat> absent = now.isBefore(nextMove) ? Optional.empty() : absentSeat();
        absent.ifPresent(seat -> {
            nextMove = now.plus(PACE);
            seat.helped = true;
        });
        if (changed) {
            publish();
        }
        return absent;
    }

    private void runClocks(Duration passed) {
        if (!started) {
            gather(passed);
        } else if (vote != null) {
            vote.left = vote.left.minus(passed);
            if (vote.left.isNegative() || vote.left.isZero()) {
                countVotes();
            }
        } else {
            seats.values().stream().filter(seat -> seat.toMove).forEach(seat -> run(seat, passed));
        }
    }

    /** The seat the server has to act for now, if any. */
    private Optional<Seat> absentSeat() {
        Optional<Seat> leaver = seats.values().stream().filter(this::hasToForfeit).findFirst().or(this::lastAiBehind);
        return leaver.isPresent() ? leaver : seats.values().stream()
                .filter(seat -> waitsFor.contains(seat.player))
                .filter(seat -> isGone(seat) || (seat.random && vote == null)).findFirst();
    }

    private void gather(Duration passed) {
        if (seats.values().stream().noneMatch(seat -> seat.seen)) {
            return;
        }
        gathering = gathering.minus(passed);
        if (gathering.isNegative() || seats.values().stream().allMatch(seat -> seat.seen)) {
            started = true;
            changed = true;
        }
    }

    private void noticeOwners() {
        if (vote != null && vote.voters.removeIf(this::isOut)) {
            vote.ballots.keySet().retainAll(vote.voters);
            changed = true;
            if (vote.voters.isEmpty()) {
                vote.about.waiting = true;
                vote = null;
            } else if (vote.ballots.size() == vote.voters.size()) {
                countVotes();
            }
        }
        for (Seat seat : seats.values()) {
            By by = by(seat);
            if (by != seat.by) {
                seat.by = by;
                if (by == By.AI) {
                    // Whoever has the seat after this AI starts afresh.
                    seat.replaced = false;
                    seat.offer = Optional.empty();
                }
                if (hasExtensions(seat)) {
                    seat.extensions = config.turnTimer().map(TurnTimer::start).orElse(0);
                    seat.turns = 0;
                }
                refill(seat);
                changed = true;
            }
        }
    }

    // -- the game --

    /** Finds out whom the game waits for, if anything happened. Without a turn timer only forfeited seats matter. */
    private void look() {
        long watermark = host.watermark();
        if (watermark != seen) {
            waitsFor = seats.keySet().stream()
                    .filter(player -> config.turnTimer().isPresent() || forfeited(player))
                    .filter(player -> RandomMoves.toMove(host.legalCommands(player))).collect(Collectors.toSet());
            seen = watermark;
        }
    }

    private void readGame() {
        if (seen == understood) {
            return;
        }
        understood = seen;
        boolean newTurn = false;
        for (Journal.Entry entry : host.journal().entriesFrom(read + 1)) {
            if (entry.firstSeq() > seen) {
                break;
            }
            read = entry.firstSeq() + entry.events().size() - 1;
            Optional<Seat> actor = seatOf(CommandActor.actorOf(entry.command()));
            for (Event event : entry.events()) {
                turnEnded(event, actor);
            }
            noticeUndo(entry, actor);
            // Nobody gets more time by going back and forth over the same step.
            if (undoing.isEmpty() && entry.events().stream().anyMatch(GameClocks::startsTurn)) {
                newTurn = true;
                // Somebody quick had their turn since the last look.
                seats.values().stream().filter(seat -> seat.random && actor.isPresent() && actor.get() != seat)
                        .forEach(this::endRandomMoves);
            }
        }
        boolean execution = host.status().phase() == GameStatus.Phase.EXECUTION;
        for (Seat seat : seats.values()) {
            boolean before = seat.toMove;
            seat.toMove = waitsFor.contains(seat.player);
            if (seat.random && !seat.toMove) {
                endRandomMoves(seat);
            }
            boolean goesBack = undoing.filter(back -> back == seat).isPresent();
            if (newTurn || (seat.toMove && !before && !execution && !goesBack)) {
                refill(seat);
            } else if (seat.toMove && !before && !goesBack) {
                Duration least = FLOOR.compareTo(limit(seat)) < 0 ? FLOOR : limit(seat);
                seat.left = seat.left.compareTo(least) < 0 ? least : seat.left;
            }
            changed |= before != seat.toMove || (newTurn && seat.toMove);
        }
    }

    private void noticeUndo(Journal.Entry entry, Optional<Seat> actor) {
        if (entry.command() instanceof Command.Undo) {
            undoing = actor;
        } else if (!undoing.equals(actor) || !(entry.events().getFirst() instanceof Event.UndoPointSet)) {
            undoing = Optional.empty();
        }
    }

    /** Whether every clock is full again after {@code event}. */
    private static boolean startsTurn(Event event) {
        return switch (event) {
            case Event.OrderPlaced _, Event.PlanningPhaseBegan _, Event.ExecutionPhaseBegan _, Event.ExecutionTurnAdvanced _,
                 Event.BattleStepAdvanced _, Event.RegroupingPhaseBegan _, Event.RegroupingStepAdvanced _ -> true;
            default -> false;
        };
    }

    /** Counts a turn for extensions: placing an order, or carrying one out. */
    private void turnEnded(Event event, Optional<Seat> actor) {
        switch (event) {
            case Event.OrderPlaced _ -> actor.ifPresent(this::completedTurn);
            case Event.ExecutionPhaseBegan began -> turnOf = seatOf(began.firstPlayer());
            case Event.ExecutionTurnAdvanced advanced -> {
                turnOf.ifPresent(this::completedTurn);
                turnOf = seatOf(advanced.next());
                seats.values().forEach(seat -> seat.helped = seat.random);
            }
            case Event.RegroupingPhaseBegan _ -> {
                turnOf.ifPresent(this::completedTurn);
                turnOf = Optional.empty();
            }
            default -> {
                // No turn ends with it.
            }
        }
    }

    private void completedTurn(Seat seat) {
        boolean own = !seat.helped;
        // Random moves may still be going on, if it is the seat's turn again right away.
        seat.helped = seat.random;
        TurnTimer timer = config.turnTimer().orElseThrow();
        if (!own || !hasExtensions(seat) || seat.extensions >= timer.max()) {
            return;
        }
        seat.turns++;
        if (seat.turns >= timer.everyTurns()) {
            seat.turns = 0;
            seat.extensions++;
            changed = true;
        }
    }

    private Optional<Seat> seatOf(PlayerId player) {
        Seat own = seats.get(player);
        return own != null ? Optional.of(own)
                : seats.values().stream().filter(seat -> host.actingAs(seat.player).equals(player)).findFirst();
    }

    // -- the clocks --

    private By by(Seat seat) {
        if (seat.votedOut) {
            return By.REMOVED;
        }
        if (forfeited(seat.player)) {
            return By.FORFEITED;
        }
        if (ai.test(seat.player)) {
            return By.AI;
        }
        return seat.replaced ? By.AI_COMING : By.HUMAN;
    }

    private Duration limit(Seat seat) {
        Duration turn = config.turnTimer().map(TurnTimer::limit).orElse(Duration.ZERO);
        return by(seat) != By.AI_COMING || turn.compareTo(ARRIVAL) > 0 ? turn : ARRIVAL;
    }

    private boolean hasExtensions(Seat seat) {
        return by(seat) == By.HUMAN || by(seat) == By.AI;
    }

    private void refill(Seat seat) {
        seat.left = limit(seat);
    }

    private void run(Seat seat, Duration passed) {
        if (seat.random || seat.waiting || isGone(seat)) {
            return;
        }
        seat.left = seat.left.minus(passed);
        if (!seat.left.isNegative() && !seat.left.isZero()) {
            return;
        }
        changed = true;
        if (hasExtensions(seat) && seat.extensions > 0) {
            seat.extensions--;
            refill(seat);
        } else {
            seat.left = Duration.ZERO;
            seat.random = true;
            seat.here = false;
            seat.moves = 0;
        }
    }

    private void moveFor(Seat seat) {
        boolean made;
        if (hasToForfeit(seat) || lastAiBehind().filter(behind -> behind == seat).isPresent()) {
            made = host.submit(seat.player, new Command.Forfeit(seat.player)) instanceof GameHost.Accepted;
        } else {
            made = moves.play(seat.player, isGone(seat) ? RandomMoves.PATIENCE : seat.moves++);
        }
        if (!made) {
            LOG.warn("no move was accepted for seat {}", seat.player.leader());
            nextMove = nextMove.plus(PACE.multipliedBy(10));
        }
    }

    private void endRandomMoves(Seat seat) {
        seat.random = false;
        seat.moves = 0;
        refill(seat);
        changed = true;
        if (by(seat) != By.HUMAN || seat.here || isOut(seat.player) || ++seat.strikes < STRIKES) {
            return;
        }
        List<PlayerId> voters = seats.values().stream()
                .filter(other -> other != seat && by(other) == By.HUMAN && !isOut(other.player))
                .map(other -> other.player).toList();
        if (voters.isEmpty()) {
            seat.waiting = true;
        } else if (vote == null) {
            vote = new Vote(seat, voters);
        }
    }

    // -- forfeits --

    private boolean forfeited(PlayerId player) {
        return host.currentState().forfeited().contains(player);
    }

    /** Forfeited, or eliminated by the others. */
    private boolean isOut(PlayerId player) {
        return WinQuery.isOut(host.currentState(), player);
    }

    /** Whether the seat plays no more. */
    private boolean isGone(Seat seat) {
        return seat.votedOut || forfeited(seat.player);
    }

    private boolean hasToForfeit(Seat seat) {
        return (seat.votedOut || seat.released) && !isOut(seat.player);
    }

    /**
     * An AI wants to give up: its human opponents decide.
     *
     * @return false if this seat can't ask, or nobody can answer
     */
    public synchronized boolean askToForfeit(PlayerId player) {
        if (timeUp || over || !mayAsk(player)) {
            return false;
        }
        GameState state = host.currentState();
        List<PlayerId> opponents = seats.keySet().stream()
                .filter(other -> !VariantQuery.areTeammates(state, player, other)).filter(this::mayAnswer).toList();
        if (!offers.ask(player, opponents, host.status().round())) {
            return false;
        }
        asked = true;
        publish();
        return true;
    }

    /** @return false if {@code ai} doesn't ask this seat whether it may give up */
    public synchronized boolean answerForfeit(PlayerId player, PlayerId ai, boolean accept) {
        if (timeUp || over) {
            return false;
        }
        // What is out of date must not be answered.
        settleOffers();
        if (!offers.answer(player, ai, accept)) {
            return false;
        }
        settleOffers();
        publish();
        return true;
    }

    private void settleOffers() {
        changed |= offers.tidy(host.status().round(), this::mayAsk, this::mayAnswer);
        for (PlayerId leaving : offers.settle()) {
            seats.get(leaving).released = true;
            changed = true;
        }
    }

    /** An AI without a teammate, whom it would leave alone. */
    private boolean mayAsk(PlayerId player) {
        GameState state = host.currentState();
        Seat seat = seats.get(player);
        return seat != null && by(seat) == By.AI && !isOut(player)
                && seats.keySet().stream().noneMatch(other -> VariantQuery.areTeammates(state, player, other) && !isOut(other));
    }

    private boolean mayAnswer(PlayerId player) {
        return by(seats.get(player)) == By.HUMAN && !isOut(player);
    }

    /** After a forfeit left only AIs: the one that is furthest behind, counting teams together. */
    private Optional<Seat> lastAiBehind() {
        GameState state = host.currentState();
        List<Seat> left = seats.values().stream().filter(seat -> !isOut(seat.player)).toList();
        if (state.forfeited().isEmpty() || left.stream().anyMatch(seat -> by(seat) == By.HUMAN)) {
            return Optional.empty();
        }
        return left.stream().min(Comparator.comparingInt(seat -> VariantQuery.withTeammates(state, List.of(seat.player)).stream()
                .mapToInt(player -> conquestPoints(state, player)).sum()));
    }

    private static int conquestPoints(GameState state, PlayerId player) {
        Player known = state.players().get(player);
        return known == null ? 0 : known.conquestPoints();
    }

    // -- the players --

    /** A seat opened its event stream. It gets the clocks at once, if the game has any. */
    public synchronized void greet(Subscriber subscriber) {
        Seat seat = seats.get(subscriber.viewer());
        if (seat != null) {
            seat.seen = true;
        }
        if (config.any() || asked) {
            subscriber.show(snapshot());
        }
    }

    /** The player of a seat is there: they moved, or said so. Ends a vote about them. */
    public synchronized void present(PlayerId player) {
        Seat seat = seats.get(player);
        if (seat == null) {
            return;
        }
        seat.here = true;
        if (seat.strikes == 0 && !seat.waiting) {
            return;
        }
        seat.strikes = 0;
        if (seat.waiting) {
            seat.waiting = false;
            refill(seat);
        }
        if (vote != null && vote.about == seat) {
            vote = null;
        }
        publish();
    }

    /**
     * @param key the provider whose saved API key the voter offers for the AI
     * @return false if there is no vote this seat may take part in
     */
    public synchronized boolean vote(PlayerId player, Choice choice, Optional<String> key) {
        if (vote == null || !vote.voters.contains(player)) {
            return false;
        }
        vote.ballots.put(player, new Ballot(choice, choice == Choice.AI ? key : Optional.empty()));
        if (vote.ballots.size() == vote.voters.size()) {
            countVotes();
        }
        publish();
        return true;
    }

    /** With more than half of the votes against it the seat forfeits. Otherwise, also without any vote, an AI takes it. */
    private void countVotes() {
        Seat seat = vote.about;
        long remove = vote.ballots.values().stream().filter(ballot -> ballot.choice() == Choice.REMOVE).count();
        if (remove * 2 > vote.ballots.size()) {
            seat.votedOut = true;
        } else {
            seat.replaced = true;
            seat.offer = vote.ballots.entrySet().stream()
                    .filter(entry -> entry.getValue().key().isPresent())
                    .map(entry -> new Offer(entry.getKey(), entry.getValue().key().get())).findFirst();
        }
        seat.strikes = 0;
        refill(seat);
        vote = null;
        changed = true;
    }

    // -- reads --

    public synchronized boolean timeUp() {
        return timeUp;
    }

    /** Why the holder of a seat's token may not move, if so. */
    public synchronized Optional<String> refusal(PlayerId player) {
        if (timeUp) {
            return Optional.of("The game's time is up");
        }
        Seat seat = seats.get(player);
        if (seat == null) {
            return Optional.empty();
        }
        if (seat.votedOut || by(seat) == By.AI_COMING) {
            return Optional.of("The other players voted this seat out");
        }
        return forfeited(player) ? Optional.of("This seat has forfeited the game") : Optional.empty();
    }

    /** Why the holder of a seat's token may not make this move now, if so. */
    public synchronized Optional<String> refusal(PlayerId player, Command command) {
        Seat seat = seats.get(player);
        // Otherwise a player without time left could hold up the game for good.
        return command instanceof Command.Undo && seat != null && seat.random
                ? Optional.of("Out of time: the server is moving for this seat") : refusal(player);
    }

    /** The seats an AI should take over, with the API key offered for it. */
    public synchronized Map<PlayerId, Optional<Offer>> aiWanted() {
        Map<PlayerId, Optional<Offer>> wanted = new LinkedHashMap<>();
        seats.values().stream().filter(seat -> by(seat) == By.AI_COMING)
                .forEach(seat -> wanted.put(seat.player, seat.offer));
        return wanted;
    }

    /** See {@link Turns#now}. Nobody once the time is up. */
    public Map<PlayerId, OptionalLong> waitingFor() {
        return timeUp() ? Map.of() : turns.now();
    }

    /** The seats an AI plays, as far as the server was told. */
    public List<PlayerId> ais() {
        return seats.keySet().stream().filter(ai).toList();
    }

    public synchronized ClockSnapshot snapshot() {
        Instant now = clock.instant();
        // What has passed since the last tick isn't taken off the clocks yet.
        Duration passed = Duration.between(last, now);
        boolean running = started && vote == null && !timeUp && !over;
        return new ClockSnapshot(
                config.gameEndsAt().filter(_ -> !over).map(end -> notNegative(Duration.between(now, end))), timeUp, config.turnTimer(), started,
                seats.values().stream().map(seat -> new ClockSnapshot.Seat(seat.player, by(seat),
                        running && seat.toMove && !seat.waiting && !isGone(seat)
                                ? Optional.of(notNegative(seat.left.minus(passed))) : Optional.empty(),
                        limit(seat), seat.extensions, seat.random && running, seat.strikes)).toList(),
                Optional.ofNullable(vote).map(open -> new ClockSnapshot.Vote(open.about.player,
                        notNegative(open.left.minus(passed)), List.copyOf(open.voters), List.copyOf(open.ballots.keySet()))),
                timeUp || over ? List.of() : offers.snapshot());
    }

    private static Duration notNegative(Duration duration) {
        return duration.isNegative() ? Duration.ZERO : duration;
    }

    private void publish() {
        changed = false;
        if (config.any() || asked) {
            everyone.accept(snapshot());
        }
    }
}
