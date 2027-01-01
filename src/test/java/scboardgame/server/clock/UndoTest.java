package scboardgame.server.clock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import engine.EngineImpl;
import engine.ReduceResult;
import engine.catalog.CatalogFixtures;
import engine.command.Command;
import engine.event.Event;
import engine.state.GameState;
import engine.state.PlayerId;
import engine.state.Variant;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import scboardgame.server.host.GameHost;
import scboardgame.server.host.Journal;

/** Games in which moves are undone. */
class UndoTest {

    private static final EngineImpl ENGINE = new EngineImpl(CatalogFixtures.m1Stub());
    private static final Duration A_WHILE = Duration.ofSeconds(5);

    private static Table table(long seed, boolean broodWar) {
        Table table = new Table(2, seed, new ClockConfig(Optional.empty(), Optional.of(Table.TIMER)), broodWar, Variant.UNDO);
        table.sitDown();
        return table;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theJournalLeadsToTheSameGame(boolean broodWar) {
        try (Table table = table(4242L, broodWar)) {
            Random random = new Random(1);
            int undone = 0;
            for (int i = 0; i < 400 && !table.over(); i++) {
                PlayerId player = table.toMove().getFirst();
                table.move(player);
                while (table.host.viewFor(player).undoableMoves() > 0 && random.nextInt(2) == 0) {
                    assertInstanceOf(GameHost.Accepted.class, table.host.submit(player, new Command.Undo(player)));
                    undone++;
                }
            }
            assertTrue(undone > 10, "undone: " + undone);

            Journal journal = table.host.journal();
            List<Command> commands = journal.entriesFrom(1).stream().map(Journal.Entry::command).toList();
            assertEquals(table.host.currentState(), refold(table.seed, commands));
        }
    }

    private static GameState refold(Journal.Seed seed, List<Command> commands) {
        GameState state = GameState.newGame(seed.players(), seed.ruleset(), seed.seed());
        for (Command command : commands) {
            state = ((ReduceResult.Reduced) ENGINE.reduce(state, command)).state();
        }
        return state;
    }

    /** Otherwise a player could keep the clock full for good. */
    @ParameterizedTest
    @CsvSource({"3, true", "112, false"})
    void goingBackAndForthOverAStepDoesNotFillTheClock(long seed, boolean stillToMove) {
        try (Table table = table(seed, false)) {
            Command step = playUntilAStepThatCanBeUndone(table, stillToMove);
            PlayerId player = step.player();
            submit(table, player, new Command.Undo(player));
            table.pass(Duration.ZERO);
            Duration left = table.seat(player).left().orElseThrow();

            for (int i = 1; i <= 8; i++) {
                table.pass(A_WHILE);
                submit(table, player, step);
                table.pass(Duration.ZERO);
                submit(table, player, new Command.Undo(player));
                table.pass(Duration.ZERO);
                assertEquals(Optional.of(left.minus(A_WHILE.multipliedBy(i))), table.seat(player).left());
            }
        }
    }

    private static Command playUntilAStepThatCanBeUndone(Table table, boolean stillToMove) {
        for (int i = 0; i < 5_000 && !table.over(); i++) {
            table.move(table.toMove().getFirst());
            Journal.Entry last = table.host.journal().entriesFrom(1).getLast();
            if (last.events().stream().anyMatch(Event.RegroupingStepAdvanced.class::isInstance)
                    && last.events().getFirst() instanceof Event.UndoPointSet
                    && table.toMove().contains(last.command().player()) == stillToMove) {
                return last.command();
            }
        }
        throw new AssertionError("no such step");
    }

    private static void submit(Table table, PlayerId player, Command command) {
        assertInstanceOf(GameHost.Accepted.class, table.host.submit(player, command));
    }

    @Test
    void aSeatWithoutTimeCanNotUndoTheServersMoves() {
        try (Table table = table(4242L, false)) {
            PlayerId late = table.toMove().getFirst();
            Command undo = new Command.Undo(late);
            assertEquals(Optional.empty(), table.clocks.refusal(late, undo));
            table.pass(Table.LIMIT);
            table.pass(Table.LIMIT);
            assertTrue(table.seat(late).random());
            assertTrue(table.clocks.refusal(late, undo).isPresent());
            assertEquals(Optional.empty(), table.clocks.refusal(late, new Command.Forfeit(late)));
        }
    }
}
