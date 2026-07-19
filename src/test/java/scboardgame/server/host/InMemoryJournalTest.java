package scboardgame.server.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import engine.catalog.Faction;
import engine.command.Command;
import engine.event.Event;
import engine.state.PlayerId;
import engine.state.Ruleset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.pcollections.HashTreePSet;
import org.pcollections.TreePVector;

class InMemoryJournalTest {

    private final Journal.Seed seed = new Journal.Seed(
            TreePVector.from(List.of(new PlayerId("player1"), new PlayerId("player2"))),
            new Ruleset(false, HashTreePSet.empty()),
            5L);

    @Test
    void startsEmptyAndCarriesItsSeedRecord() {
        InMemoryJournal journal = new InMemoryJournal(seed);

        assertSame(seed, journal.seed());
        assertEquals(0, journal.size());
        assertEquals(List.of(), journal.entriesFrom(0));
    }

    @Test
    void appendGrowsSizeAndEntriesFromFiltersByFirstSeq() {
        InMemoryJournal journal = new InMemoryJournal(seed);
        Command first = new Command.ChooseFaction(new PlayerId("player1"), Faction.RAYNOR);
        Command second = new Command.ChooseFaction(new PlayerId("player2"), Faction.MENGSK);
        Event.FactionChosen firstEvent = new Event.FactionChosen(new PlayerId("player1"), Faction.RAYNOR);
        Event.FactionChosen secondEvent = new Event.FactionChosen(new PlayerId("player2"), Faction.MENGSK);

        journal.append(1, first, List.of(firstEvent));
        journal.append(2, second, List.of(secondEvent));

        assertEquals(2, journal.size());
        assertEquals(
                List.of(new Journal.Entry(1, first, List.of(firstEvent)), new Journal.Entry(2, second, List.of(secondEvent))),
                journal.entriesFrom(0));
        assertEquals(
                List.of(new Journal.Entry(2, second, List.of(secondEvent))),
                journal.entriesFrom(2));
        assertEquals(List.of(), journal.entriesFrom(3));
    }
}
