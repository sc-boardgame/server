package scboardgame.server.clock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import engine.EngineImpl;
import engine.ReduceResult;
import engine.catalog.CatalogFixtures;
import engine.command.Command;
import engine.query.WinQuery;
import engine.state.Frame;
import engine.state.GameState;
import engine.state.Player;
import engine.state.PlayerId;
import engine.state.Variant;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import scboardgame.server.clock.ClockSnapshot.By;
import scboardgame.server.clock.GameClocks.Choice;
import scboardgame.server.host.GameHost;
import scboardgame.server.host.Journal;

class GameClocksTest {

    private static final PlayerId ONE = new PlayerId("player1");
    private static final PlayerId TWO = new PlayerId("player2");
    private static final PlayerId THREE = new PlayerId("player3");
    private static final Duration SECOND = Duration.ofSeconds(1);

    @Test
    void theGameTimerStopsTheGame() {
        ClockConfig config = new ClockConfig(Optional.of(Table.START.plus(Duration.ofHours(12))), Optional.empty());
        try (Table table = new Table(2, 1L, config, false)) {
            table.pass(Duration.ofHours(12).minus(SECOND));
            assertEquals(Optional.of(SECOND), table.clocks.snapshot().gameLeft());
            assertEquals(Optional.empty(), table.clocks.refusal(ONE));
            assertEquals(List.of(), table.published);

            table.pass(SECOND);
            assertTrue(table.published.getLast().timeUp());
            assertTrue(table.clocks.timeUp());
            assertTrue(table.clocks.refusal(ONE).isPresent());
            assertFalse(table.over(), "nobody wins by the clock");
        }
    }

    @Test
    void clocksStartWhenEverybodyIsThereOrHadTheTimeToCome() {
        ClockConfig config = new ClockConfig(Optional.empty(), Optional.of(Table.TIMER));
        try (Table table = new Table(2, 1L, config, false)) {
            table.pass(Duration.ofHours(1));
            table.clocks.greet(new scboardgame.server.host.Subscriber(ONE));
            table.pass(GameClocks.GATHERING);
            assertFalse(table.clocks.snapshot().started());
            table.pass(SECOND);
            assertTrue(table.clocks.snapshot().started());
        }
        try (Table table = Table.seated(2)) {
            assertTrue(table.clocks.snapshot().started());
        }
    }

    @Test
    void anExtensionRefillsTheClockThenTheServerMovesUntilItIsSomebodyElsesTurn() {
        try (Table table = Table.seated(2)) {
            PlayerId late = table.toMove().getFirst();
            assertEquals(Optional.of(Table.LIMIT), table.seat(late).left());

            table.pass(Table.LIMIT);
            assertEquals(0, table.seat(late).extensions());
            assertEquals(Optional.of(Table.LIMIT), table.seat(late).left());
            assertEquals(0, table.host.watermark());

            table.pass(Table.LIMIT);
            assertTrue(table.host.watermark() > 0, "a random move");
            for (int i = 0; i < 500 && table.toMove().contains(late); i++) {
                table.pass(GameClocks.PACE);
            }
            table.pass(Duration.ZERO);
            assertEquals(1, table.seat(late).strikes());
            assertFalse(table.seat(late).random());

            table.until(late);
            table.move(late);
            assertEquals(0, table.seat(late).strikes());
        }
    }

    @Test
    void aTurnTheServerPlaysIsNoStrikeIfThePlayerShowsUpMeanwhile() {
        try (Table table = Table.seated(2)) {
            PlayerId late = table.toMove().getFirst();
            table.pass(Table.LIMIT);
            table.pass(Table.LIMIT);
            table.clocks.present(late);
            for (int i = 0; i < 500 && table.toMove().contains(late); i++) {
                table.pass(GameClocks.PACE);
            }
            table.pass(Duration.ZERO);
            assertFalse(table.seat(late).random());
            assertEquals(0, table.seat(late).strikes());
        }
    }

    @Test
    void completedTurnsEarnExtensionsUpToTheMost() {
        try (Table table = Table.seated(2)) {
            for (int i = 0; i < 3_000 && !table.over(); i++) {
                table.move(table.toMove().getFirst());
            }
            table.players.forEach(player -> assertEquals(3, table.seat(player).extensions()));
        }
    }

    @Test
    void theOthersVoteWhileAllClocksStandStill() {
        try (Table table = Table.seated(3)) {
            table.untilVoteAbout(TWO);
            ClockSnapshot.Vote vote = table.clocks.snapshot().vote().orElseThrow();
            assertEquals(TWO, vote.about());
            assertEquals(List.of(ONE, THREE), vote.voters());
            assertTrue(table.clocks.snapshot().seats().stream().allMatch(seat -> seat.left().isEmpty()));

            assertFalse(table.clocks.vote(TWO, Choice.AI, Optional.empty()), "not about oneself");
            assertTrue(table.clocks.vote(ONE, Choice.AI, Optional.of("anthropic")));
            assertEquals(List.of(ONE), table.clocks.snapshot().vote().orElseThrow().voted());
            assertTrue(table.clocks.vote(THREE, Choice.REMOVE, Optional.empty()));

            assertEquals(Optional.empty(), table.clocks.snapshot().vote());
            assertEquals(By.AI_COMING, table.seat(TWO).by(), "a tie is no majority for removing somebody");
            assertEquals(Map.of(TWO, Optional.of(new GameClocks.Offer(ONE, "anthropic"))), table.clocks.aiWanted());
            assertTrue(table.clocks.refusal(TWO).isPresent());

            table.ais.add(TWO);
            table.pass(SECOND);
            assertEquals(By.AI, table.published.getLast().seats().get(1).by());
            assertEquals(Map.of(), table.clocks.aiWanted());
            assertEquals(Optional.empty(), table.clocks.refusal(TWO));

            table.ais.remove(TWO);
            table.pass(SECOND);
            assertEquals(By.HUMAN, table.seat(TWO).by(), "somebody new has the seat");
            assertEquals(Optional.empty(), table.clocks.refusal(TWO));
        }
    }

    @Test
    void withoutVotesAnAiTakesTheSeat() {
        try (Table table = Table.seated(3)) {
            table.untilVoteAbout(ONE);
            table.pass(GameClocks.VOTE);
            assertEquals(Map.of(ONE, Optional.empty()), table.clocks.aiWanted());
        }
    }

    @Test
    void thePlayerWhoComesBackEndsTheVote() {
        try (Table table = Table.seated(3)) {
            table.untilVoteAbout(THREE);
            table.clocks.present(THREE);
            assertEquals(Optional.empty(), table.published.getLast().vote());
            assertEquals(0, table.seat(THREE).strikes());
            assertEquals(By.HUMAN, table.seat(THREE).by());
        }
    }

    @Test
    void amongAisTheGameWaitsForItsOnlyPlayer() {
        try (Table table = Table.seated(2)) {
            table.ais.add(TWO);
            for (int i = 0; i < 20_000 && table.seat(ONE).strikes() < GameClocks.STRIKES; i++) {
                if (table.toMove().contains(TWO)) {
                    table.move(TWO);
                } else {
                    table.pass(table.seat(ONE).random() ? GameClocks.PACE : Table.LIMIT);
                }
            }
            table.until(ONE);
            long before = table.host.watermark();
            table.pass(Duration.ofHours(5));
            table.pass(Duration.ofHours(5));
            assertEquals(before, table.host.watermark());
            assertEquals(Optional.empty(), table.clocks.snapshot().vote());

            table.clocks.present(ONE);
            assertEquals(Optional.of(Table.LIMIT), table.seat(ONE).left());
        }
    }

    @Test
    void anAiHasTheClockOfAPlayerButIsNeverVotedOn() {
        try (Table table = Table.seated(3)) {
            table.ais.add(TWO);
            table.pass(Duration.ZERO);
            table.until(TWO);
            assertEquals(Optional.of(Table.LIMIT), table.seat(TWO).left());
            table.pass(Table.LIMIT);
            assertEquals(0, table.seat(TWO).extensions());
            assertEquals(Optional.of(Table.LIMIT), table.seat(TWO).left());
            for (int turns = 0; turns < GameClocks.STRIKES + 1; turns++) {
                table.until(TWO);
                table.pass(Table.LIMIT);
                assertTrue(table.seat(TWO).random());
                for (int i = 0; i < 500 && table.seat(TWO).random(); i++) {
                    table.pass(GameClocks.PACE);
                }
                assertEquals(0, table.seat(TWO).strikes());
                assertEquals(Optional.empty(), table.clocks.snapshot().vote());
            }
        }
    }

    @Test
    void anAiGetsNoMoreTimeForAMoveWithinItsTurn() {
        try (Table table = Table.seated(2)) {
            table.ais.add(TWO);
            boolean stayed = false;
            for (int i = 0; i < 3_000 && !stayed; i++) {
                table.until(TWO);
                table.pass(SECOND);
                Optional<Duration> before = table.seat(TWO).left();
                table.move(TWO);
                stayed = table.seat(TWO).left().equals(before);
            }
            assertTrue(stayed);
        }
    }

    @Test
    void anAiEarnsExtensions() {
        try (Table table = Table.seated(2)) {
            table.ais.add(TWO);
            for (int i = 0; i < 3_000 && !table.over(); i++) {
                table.move(table.toMove().getFirst());
            }
            assertEquals(3, table.seat(TWO).extensions());
        }
    }

    @Test
    void theAiThatTakesOverASeatHasTimeToArriveAndStartsAfresh() {
        try (Table table = Table.seated(3)) {
            table.untilVoteAbout(TWO);
            assertEquals(0, table.seat(TWO).extensions());
            table.pass(GameClocks.VOTE);
            table.until(TWO);
            assertEquals(By.AI_COMING, table.seat(TWO).by());
            assertEquals(Optional.of(GameClocks.ARRIVAL), table.seat(TWO).left());

            table.ais.add(TWO);
            table.pass(SECOND);
            assertEquals(Optional.of(Table.LIMIT), table.seat(TWO).left().map(left -> left.plus(SECOND)));
            assertEquals(1, table.seat(TWO).extensions());
        }
    }

    static Stream<Arguments> games() {
        return Stream.of(
                Arguments.of(2, false, new Variant[0]),
                Arguments.of(4, false, new Variant[0]),
                Arguments.of(3, true, new Variant[0]),
                Arguments.of(5, true, new Variant[0]),
                Arguments.of(4, true, new Variant[] {Variant.TEAM_PLAY}),
                Arguments.of(3, true, new Variant[] {Variant.SURVIVAL}),
                Arguments.of(4, true, new Variant[] {Variant.QUEST_FOR_URAJ_AND_KHALIS}),
                Arguments.of(3, true, new Variant[] {Variant.EYE_OF_THE_STORM}),
                Arguments.of(2, true, new Variant[] {Variant.DESPERATE_ALLIANCE}),
                Arguments.of(3, true, new Variant[] {Variant.TRUMP_CARD}));
    }

    /** Each seat in turn: the player leaves at the start, is voted out, and the others play on. */
    @ParameterizedTest
    @MethodSource("games")
    void aPlayerWhoIsVotedOutForfeitsAndTheGameGoesOnAndReplays(int players, boolean broodWar, Variant[] variants) {
        for (int leaver = 0; leaver < players; leaver++) {
            ClockConfig config = new ClockConfig(Optional.empty(), Optional.of(Table.TIMER));
            try (Table table = new Table(players, 100L + leaver, config, broodWar, variants)) {
                table.sitDown();
                PlayerId gone = table.players.get(leaver);
                table.untilVoteAbout(gone);
                table.players.forEach(player -> table.clocks.vote(player, Choice.REMOVE, Optional.empty()));
                assertEquals(By.REMOVED, table.seat(gone).by());

                int round = table.host.status().round();
                for (int i = 0; !table.over() && table.host.status().round() < round + 4; i++) {
                    assertTrue(i < 5_000, () -> "stuck at " + table.host.status() + ": " + table.players.stream()
                            .map(player -> table.host.legalCommands(player).stream().limit(3).toList()).toList());
                    Optional<PlayerId> present = table.toMove().stream().filter(player -> !player.equals(gone)).findFirst();
                    if (present.isPresent()) {
                        table.move(present.get());
                    } else {
                        table.pass(GameClocks.PACE);
                    }
                }
                assertTrue(table.over() || table.host.currentState().players().get(gone).eliminated(),
                        gone + " still plays at " + table.host.status());
                assertTrue(table.host.currentState().forfeited().contains(gone));
                assertEquals(table.host.currentState(), replayed(table));
            }
        }
    }

    private static final ClockConfig NO_LIMITS = new ClockConfig(Optional.empty(), Optional.empty());

    private static void forfeit(Table table, PlayerId player) {
        assertInstanceOf(GameHost.Accepted.class, table.host.submit(player, new Command.Forfeit(player)));
        table.clocks.present(player);
        table.pass(GameClocks.PACE);
    }

    /** Each seat in turn gives up at some point of the game; the server makes the decisions it still owes. */
    @ParameterizedTest
    @MethodSource("games")
    void withoutTimersAForfeitDoesNotHoldUpTheOthers(int players, boolean broodWar, Variant[] variants) {
        for (int leaver = 0; leaver < players; leaver++) {
            for (int movesBefore : new int[] {0, 12, 60, 150}) {
                try (Table table = new Table(players, 300L + leaver, NO_LIMITS, broodWar, variants)) {
                    for (int i = 0; i < movesBefore && !table.over(); i++) {
                        table.move(table.toMove().getFirst());
                    }
                    PlayerId gone = table.players.get(leaver);
                    if (table.over() || WinQuery.isOut(table.host.currentState(), gone)) {
                        continue;
                    }
                    forfeit(table, gone);
                    assertTrue(table.clocks.refusal(gone).isPresent());
                    int round = table.host.status().round();
                    for (int i = 0; !table.over() && table.host.status().round() < round + 2; i++) {
                        assertTrue(i < 5_000, () -> "stuck at " + table.host.status());
                        Optional<PlayerId> present = table.toMove().stream().filter(player -> !player.equals(gone)).findFirst();
                        if (present.isPresent()) {
                            table.move(present.get());
                        } else {
                            table.pass(GameClocks.PACE);
                        }
                    }
                    assertEquals(table.host.currentState(), replayed(table));
                    assertEquals(List.of(), table.published, "a game without limits shows no clocks");
                }
            }
        }
    }

    /** Whoever gives up last among people ends the game: the AIs behind give up too, at any point. */
    @ParameterizedTest
    @MethodSource("games")
    void aGameWithOnlyAisLeftEnds(int players, boolean broodWar, Variant[] variants) {
        for (int movesBefore : new int[] {0, 12, 150}) {
            try (Table table = new Table(players, 500L, NO_LIMITS, broodWar, variants)) {
                table.ais.addAll(table.players.subList(1, players));
                for (int i = 0; i < movesBefore && !table.over(); i++) {
                    table.move(table.toMove().getFirst());
                }
                if (table.over() || WinQuery.isOut(table.host.currentState(), ONE)) {
                    continue;
                }
                forfeit(table, ONE);
                for (int i = 0; i < players; i++) {
                    table.pass(GameClocks.PACE);
                }
                assertTrue(table.over(), () -> "still " + table.host.status());
                assertEquals(table.host.currentState(), replayed(table));
            }
        }
    }

    @Test
    void theLeadingAiWinsAGameThePeopleLeave() {
        try (Table table = new Table(4, 7L, NO_LIMITS, false)) {
            table.ais.addAll(List.of(TWO, THREE, new PlayerId("player4")));
            for (int i = 0; i < 20_000 && leaders(table).size() != 1; i++) {
                table.move(table.toMove().getFirst());
            }
            PlayerId leader = leaders(table).getFirst();
            assertFalse(table.over());
            table.ais.add(ONE);
            table.ais.remove(table.players.stream().filter(player -> !player.equals(leader)).findFirst().orElseThrow());
            forfeit(table, table.players.stream().filter(player -> !player.equals(leader)).findFirst().orElseThrow());
            for (int i = 0; i < 4; i++) {
                table.pass(GameClocks.PACE);
            }
            assertTrue(table.host.currentState().flow().stack().getFirst() instanceof Frame.GameOverFrame over
                    && over.winners().contains(leader));
        }
    }

    private static List<PlayerId> leaders(Table table) {
        Map<PlayerId, Player> all = table.host.currentState().players();
        int most = all.values().stream().mapToInt(Player::conquestPoints).max().orElse(0);
        return all.values().stream().filter(player -> player.conquestPoints() == most).map(Player::id).toList();
    }

    @Test
    void aVoterWhoForfeitsNoLongerCounts() {
        try (Table table = Table.seated(4)) {
            table.untilVoteAbout(TWO);
            table.clocks.vote(THREE, Choice.REMOVE, Optional.empty());
            table.clocks.vote(ONE, Choice.AI, Optional.empty());
            forfeit(table, ONE);
            assertEquals(List.of(THREE, new PlayerId("player4")),
                    table.clocks.snapshot().vote().orElseThrow().voters());
            table.clocks.vote(new PlayerId("player4"), Choice.REMOVE, Optional.empty());
            table.pass(GameClocks.PACE);
            table.pass(GameClocks.PACE);
            assertTrue(table.host.currentState().forfeited().containsAll(List.of(ONE, TWO)));
        }
    }

    private static final PlayerId FOUR = new PlayerId("player4");

    private static List<ClockSnapshot.ForfeitOffer> offers(Table table) {
        return table.clocks.snapshot().forfeitOffers();
    }

    @Test
    void anAiGivesUpOnlyWithTheConsentOfItsOpponent() {
        try (Table table = new Table(2, 11L, NO_LIMITS, false)) {
            table.ais.add(TWO);
            assertFalse(table.clocks.askToForfeit(ONE), "a person gives up without asking");
            assertTrue(table.clocks.askToForfeit(TWO));
            assertEquals(List.of(new ClockSnapshot.ForfeitOffer(TWO, List.of(ONE), List.of())), offers(table));
            assertEquals(offers(table), table.published.getLast().forfeitOffers(), "shown in a game without limits, too");
            table.pass(GameClocks.PACE);
            assertFalse(table.over());
            assertFalse(table.clocks.answerForfeit(TWO, TWO, true), "not its own voter");

            assertTrue(table.clocks.answerForfeit(ONE, TWO, true));
            table.pass(GameClocks.PACE);
            assertTrue(table.over());
            assertTrue(table.host.currentState().forfeited().contains(TWO));
            assertEquals(List.of(), offers(table));
            assertEquals(table.host.currentState(), replayed(table));
        }
    }

    @Test
    void anAiThatIsRefusedPlaysOnAndAsksNoMoreInThisRound() {
        try (Table table = new Table(2, 11L, NO_LIMITS, false)) {
            table.ais.add(TWO);
            table.clocks.askToForfeit(TWO);
            assertTrue(table.clocks.answerForfeit(ONE, TWO, false));
            table.pass(GameClocks.PACE);
            assertEquals(List.of(), offers(table));
            assertTrue(table.host.currentState().forfeited().isEmpty());
            assertFalse(table.clocks.askToForfeit(TWO));
            assertFalse(table.clocks.answerForfeit(ONE, TWO, true), "the answer stands");
            nextRound(table);
            assertTrue(table.clocks.askToForfeit(TWO));
        }
    }

    /** Three people against one AI, then two. */
    @ParameterizedTest
    @CsvSource({"3, yes, false", "3, yes no, false", "3, yes yes, true", "3, no yes yes, true", "3, no no, false",
            "2, yes, false", "2, yes no, false", "2, no, false", "2, yes yes, true"})
    void moreThanHalfOfTheOpponentsHaveToAgree(int people, String answers, boolean gone) {
        try (Table table = new Table(people + 1, 11L, NO_LIMITS, false)) {
            PlayerId ai = table.players.getLast();
            table.ais.add(ai);
            table.clocks.askToForfeit(ai);
            String[] given = answers.split(" ");
            for (int i = 0; i < given.length; i++) {
                assertTrue(table.clocks.answerForfeit(table.players.get(i), ai, given[i].equals("yes")));
            }
            table.pass(GameClocks.PACE);
            assertEquals(gone, table.host.currentState().forfeited().contains(ai));
            assertFalse(table.over());
        }
    }

    @Test
    void anOfferNobodyAnswersEndsWithTheRound() {
        try (Table table = new Table(3, 11L, NO_LIMITS, false)) {
            table.ais.add(TWO);
            table.clocks.askToForfeit(TWO);
            table.clocks.answerForfeit(ONE, TWO, true);
            nextRound(table);
            table.pass(GameClocks.PACE);
            assertEquals(List.of(), offers(table));
            assertEquals(List.of(), table.published.getLast().forfeitOffers());
            assertTrue(table.host.currentState().forfeited().isEmpty());
        }
    }

    @Test
    void onlyPeopleStillInTheGameAnswer() {
        try (Table table = new Table(4, 11L, NO_LIMITS, false)) {
            table.ais.addAll(List.of(TWO, THREE));
            table.clocks.askToForfeit(TWO);
            assertEquals(List.of(ONE, FOUR), offers(table).getFirst().voters());
            assertFalse(table.clocks.answerForfeit(THREE, TWO, true));
            table.clocks.answerForfeit(ONE, TWO, true);
            assertEquals(1, offers(table).size(), "one of two is a tie");
            forfeit(table, FOUR);
            table.pass(GameClocks.PACE);
            assertTrue(table.host.currentState().forfeited().contains(TWO), "one of one is enough");
        }
    }

    @Test
    void anAiDoesNotLeaveItsTeammateAlone() {
        try (Table table = new Table(4, 11L, NO_LIMITS, false, Variant.TEAM_PLAY)) {
            table.ais.add(TWO);
            assertFalse(table.clocks.askToForfeit(TWO));
        }
    }

    private static void nextRound(Table table) {
        int round = table.host.status().round();
        for (int i = 0; i < 5_000 && table.host.status().round() == round; i++) {
            table.move(table.toMove().getFirst());
        }
    }

    private static GameState replayed(Table table) {
        EngineImpl engine = new EngineImpl(CatalogFixtures.m1Stub());
        GameState state = GameState.newGame(table.seed.players(), table.seed.ruleset(), table.seed.seed());
        for (Journal.Entry entry : table.host.journal().entriesFrom(0)) {
            state = ((ReduceResult.Reduced) engine.reduce(state, entry.command())).state();
        }
        return state;
    }
}
