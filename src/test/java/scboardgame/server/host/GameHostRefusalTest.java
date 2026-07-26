package scboardgame.server.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import engine.catalog.CatalogFixtures;
import engine.command.Command;
import engine.command.Rejection;
import engine.rules.RuleId;
import engine.state.GameState;
import engine.state.OrderType;
import engine.state.PlayerId;
import org.junit.jupiter.api.Test;
import org.pcollections.HashTreePSet;
import org.pcollections.TreePVector;
import scboardgame.server.bootstrap.Bootstrap;

/**
 * The refusal-path test (S1 phase doc): submitting a command {@code legalCommands} would never
 * offer must come back as {@code SubmitResult.Refused} carrying the engine's typed {@code
 * Rejection}, and must leave {@code current}/{@code nextSeq}/the journal completely untouched —
 * the "on Refused, return without touching state/seq/journal" half of the writer body
 * (architecture.md §2.3).
 */
class GameHostRefusalTest {

    @Test
    void aRefusedCommandLeavesStateSeqAndJournalUntouched() {
        Bootstrap.Provisioned provisioned = Bootstrap.twoPlayerBaseGame(99L);
        Journal journal = new InMemoryJournal(new Journal.Seed(
                TreePVector.from(provisioned.seats()), provisioned.ruleset(), provisioned.seed()));
        GameHost host = new GameHost(CatalogFixtures.m1Stub(), provisioned.state(), journal);
        try {
            GameState before = host.currentState();
            int journalSizeBefore = journal.size();

            // PlaceOrder is legal only once a PlanningFrame is the root frame; a fresh newGame
            // state sits on Frame.SetupFrame, so this must be refused with WrongPhase
            // (RuleId.RND_BG_030) regardless of which seat submits it.
            PlayerId player = provisioned.seats().get(0);
            Command illegal =
                    new Command.PlaceOrder(player, OrderType.BUILD, new engine.state.PlanetId("nowhere"), false);

            GameHost.SubmitResult result = host.submit(player, illegal);

            GameHost.Refused refused = assertInstanceOf(GameHost.Refused.class, result);
            assertInstanceOf(Rejection.WrongPhase.class, refused.rejection());
            assertEquals(RuleId.RND_BG_030, ((Rejection.WrongPhase) refused.rejection()).rule());

            assertEquals(before, host.currentState(), "current must be byte-for-byte unchanged after a refusal");
            assertEquals(journalSizeBefore, journal.size(), "the journal must not grow on a refusal");
            assertEquals(0, journal.entriesFrom(0).size(), "no entry should have been appended");

            // The seq counter is untouched too: the very next accepted command still gets seq 1.
            PlayerId chooser = findFirstPlayer(host, provisioned.seats());
            GameHost.SubmitResult accepted = host.submit(chooser,
                    new Command.ChooseFaction(chooser, engine.catalog.Faction.RAYNOR));
            GameHost.Accepted ok = assertInstanceOf(GameHost.Accepted.class, accepted);
            assertEquals(1, ok.firstSeq(), "the refusal must not have consumed any seq");
        } finally {
            host.close();
        }
    }

    /** The randomly-determined first player is whichever seat a ChooseFaction attempt is accepted for. */
    private static PlayerId findFirstPlayer(GameHost host, java.util.List<PlayerId> seats) {
        for (PlayerId seat : seats) {
            for (Command candidate : host.legalCommands(seat)) {
                if (candidate instanceof Command.ChooseFaction chooseFaction
                        && chooseFaction.faction() == engine.catalog.Faction.RAYNOR) {
                    return seat;
                }
            }
        }
        throw new IllegalStateException("no seat currently offers ChooseFaction(RAYNOR)");
    }
}
