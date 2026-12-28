package scboardgame.server.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.fasterxml.jackson.databind.JsonNode;
import engine.Engine;
import engine.EngineImpl;
import engine.ReduceResult;
import engine.catalog.Catalog;
import engine.catalog.CatalogFixtures;
import engine.command.Command;
import engine.state.GameState;
import engine.state.PlayerId;
import engine.state.Ruleset;
import engine.state.Variant;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.pcollections.HashTreePSet;
import org.pcollections.TreePVector;
import scboardgame.server.codec.OutboundJson;
import scboardgame.server.host.GameDriver;
import scboardgame.server.host.GameHost;
import scboardgame.server.host.GameStatus;
import scboardgame.server.host.InMemoryJournal;
import scboardgame.server.host.Journal;

class RecordingTest {

    private static final PlayerId ONE = new PlayerId("player1");
    private static final PlayerId TWO = new PlayerId("player2");

    private final Catalog catalog = CatalogFixtures.m1Stub();
    private final Engine engine = new EngineImpl(catalog);

    /** The whole promise: after every command, exactly what {@code GET /api/view} showed the seat. */
    @Test
    void everyStepIsTheViewTheSeatHadThen() throws Exception {
        assertEveryStepIsRight(playedRound());
    }

    @Test
    void movesThatWereUndoneAreShownAndTakenBack() throws Exception {
        Journal.Seed seed = new Journal.Seed(
                TreePVector.from(List.of(ONE, TWO)), new Ruleset(false, HashTreePSet.singleton(Variant.UNDO)), 42L);
        InMemoryJournal journal = new InMemoryJournal(seed);
        int undone = 0;
        try (GameHost host = new GameHost(catalog, engine,
                GameState.newGame(seed.players(), seed.ruleset(), seed.seed()), journal)) {
            Random random = new Random(1);
            for (int i = 0; undone < 10; i++) {
                PlayerId seat = List.of(ONE, TWO).get(i % 2);
                List<Command> offered = host.legalCommands(seat).stream()
                        .filter(command -> !command.getClass().getSimpleName().startsWith("Destroy")).toList();
                if (!offered.isEmpty()) {
                    host.submit(seat, offered.get(random.nextInt(offered.size())));
                }
                if (host.viewFor(seat).undoableMoves() > 1) {
                    host.submit(seat, new Command.Undo(seat));
                    undone++;
                }
            }
        }
        assertEveryStepIsRight(journal);
    }

    private void assertEveryStepIsRight(Journal journal) throws Exception {
        for (PlayerId seat : List.of(ONE, TWO)) {
            JsonNode recording = record(journal, seat);
            assertEquals(seat.leader(), recording.get("player").asText());
            assertEquals(journal.size(), recording.get("steps").size());

            Journal.Seed seed = journal.seed();
            GameState state = GameState.newGame(seed.players(), seed.ruleset(), seed.seed());
            JsonNode view = recording.get("start");
            assertEquals(asJson(engine.viewFor(state, seat)), view);
            int step = 0;
            for (Journal.Entry entry : journal.entriesFrom(1)) {
                state = ((ReduceResult.Reduced) engine.reduce(state, entry.command())).state();
                JsonNode recorded = recording.get("steps").get(step++);
                view = Deltas.apply(view, recorded.get("delta"));
                assertEquals(asJson(engine.viewFor(state, seat)), view, "after step " + step);
                assertEquals(entry.events().size(), recorded.get("events").size());
                assertEquals(entry.firstSeq() + entry.events().size() - 1, recorded.get("seq").asLong());
            }
        }
    }

    @Test
    void seatsDoNotShareWhatOnlyOneOfThemSaw() throws Exception {
        Journal journal = playedRound();
        assertNotEquals(record(journal, ONE).get("steps"), record(journal, TWO).get("steps"));
    }

    /** In Trump Card, Jim Raynor's seat is shown the Overmind's view while it decides for the Overmind. */
    @Test
    void raynorsSeatSeesTheOvermindsViewWhileItActsForIt() throws Exception {
        List<PlayerId> seats = List.of(ONE, TWO, new PlayerId("player3"));
        Journal.Seed seed = new Journal.Seed(
                TreePVector.from(seats), new Ruleset(true, HashTreePSet.singleton(Variant.TRUMP_CARD)), 7L);
        InMemoryJournal journal = new InMemoryJournal(seed);
        try (GameHost host = new GameHost(catalog, engine,
                GameState.newGame(seed.players(), seed.ruleset(), seed.seed()), journal)) {
            while (host.status().phase() == GameStatus.Phase.SETUP) {
                for (PlayerId seat : seats) {
                    List<Command> offered = host.legalCommands(seat);
                    if (!offered.isEmpty()) {
                        host.submit(seat, offered.get(0));
                    }
                }
            }
            int acting = 0;
            for (PlayerId seat : seats) {
                JsonNode recording = record(journal, seat);
                JsonNode view = recording.get("start");
                for (JsonNode step : recording.get("steps")) {
                    view = Deltas.apply(view, step.get("delta"));
                }
                assertEquals(asJson(host.viewFor(seat)), view);
                acting += host.actingAs(seat).equals(seat) ? 0 : 1;
            }
            assertEquals(1, acting);
        }
    }

    private Journal playedRound() {
        Journal.Seed seed = new Journal.Seed(
                TreePVector.from(List.of(ONE, TWO)), new Ruleset(true, HashTreePSet.empty()), 42L);
        InMemoryJournal journal = new InMemoryJournal(seed);
        GameHost host = new GameHost(catalog, engine,
                GameState.newGame(seed.players(), seed.ruleset(), seed.seed()), journal);
        try {
            GameDriver.driveOneFullRound(host, engine, List.of(ONE, TWO));
        } finally {
            host.close();
        }
        return journal;
    }

    private JsonNode record(Journal journal, PlayerId seat) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Recording.write(engine, journal.seed(), journal.entriesFrom(1), seat, out);
        return OutboundJson.mapper().readTree(out.toByteArray());
    }

    /** Through text, so that numbers compare by value and not by Jackson's node type. */
    private static JsonNode asJson(Object value) throws Exception {
        return OutboundJson.mapper().readTree(OutboundJson.encode(value).toString());
    }
}
