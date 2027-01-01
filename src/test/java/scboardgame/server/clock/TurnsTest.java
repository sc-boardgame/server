package scboardgame.server.clock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import engine.state.PlayerId;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class TurnsTest {

    private static final ClockConfig NO_LIMITS = new ClockConfig(Optional.empty(), Optional.empty());

    private static Table table() {
        return new Table(3, 4242L, NO_LIMITS, true);
    }

    /** The seats that have done nothing in their turn yet. */
    private static Map<PlayerId, Long> turns(Table table) {
        return table.clocks.waitingFor().entrySet().stream().filter(seat -> seat.getValue().isPresent())
                .collect(Collectors.toMap(Map.Entry::getKey, seat -> seat.getValue().getAsLong()));
    }

    @Test
    void theFirstPlayerHasATurnBeforeAnybodyMoved() {
        try (Table table = table()) {
            assertEquals(Map.of(table.toMove().getFirst(), 0L), turns(table));
            table.move(table.toMove().getFirst());
            assertEquals(Set.copyOf(table.toMove()), table.clocks.waitingFor().keySet());
        }
    }

    @Test
    void aTurnKeepsItsNumberWhileItLastsAndNoOtherTurnOfTheSeatHasIt() {
        try (Table table = table()) {
            Map<PlayerId, Long> before = Map.of();
            Map<PlayerId, Set<Long>> ended = new HashMap<>();
            int turns = 0;
            for (int i = 0; i < 600 && !table.toMove().isEmpty(); i++) {
                PlayerId mover = table.toMove().getFirst();
                table.move(mover);
                Map<PlayerId, Long> now = turns(table);

                assertFalse(now.containsKey(mover), "who just moved knows that it is their turn");
                assertEquals(Set.copyOf(table.toMove()), table.clocks.waitingFor().keySet());
                for (PlayerId seat : table.players) {
                    Long had = before.get(seat);
                    Long has = now.get(seat);
                    if (had != null && has != null) {
                        assertEquals(had, has, "others moved while " + seat + " was still to move");
                    }
                    if (had != null && has == null) {
                        ended.computeIfAbsent(seat, _ -> new HashSet<>()).add(had);
                    }
                    if (had == null && has != null) {
                        turns++;
                    }
                }
                if (before.containsKey(mover)) {
                    Long next = now.get(mover);
                    assertNotEquals(before.get(mover), next);
                }
                before = now;
            }
            assertTrue(turns > 50, turns + " turns");
            assertTrue(ended.values().stream().allMatch(numbers -> numbers.size() > 10), "every turn has its own number: " + ended);
        }
    }

    @Test
    void nobodyHasATurnOnceTheTimeIsUp() {
        try (Table table = new Table(2, 4242L, new ClockConfig(Optional.of(Table.START), Optional.empty()), false)) {
            table.sitDown();
            assertEquals(Map.of(), table.clocks.waitingFor());
        }
    }
}
