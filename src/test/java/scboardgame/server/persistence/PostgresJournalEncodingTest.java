package scboardgame.server.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import engine.state.PlayerId;
import engine.state.Ruleset;
import engine.state.Variant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.pcollections.HashTreePSet;
import org.pcollections.TreePVector;
import scboardgame.server.codec.RulesetCodec;
import scboardgame.server.host.Journal;

/**
 * The two pure functions {@code PostgresJournal} depends on that need <b>no database at all</b> —
 * deliberately split out of the DB-backed test classes so they actually run everywhere, including on
 * a machine with no Docker.
 *
 * <p>Both are load-bearing in a way that is easy to miss:
 * <ul>
 *   <li>{@code jsonEquals} decides, on the ambiguous-commit retry path, whether a stored command is
 *       <em>ours</em>. Get it wrong in the strict direction and a healthy game is declared fenced
 *       and taken down; get it wrong in the lax direction and a genuine split-brain goes unnoticed.
 *   <li>{@code decodeSeed} reconstructs the seed the entire fold is anchored on. Silently
 *       reordering the players there would rebuild a <em>different game</em> that still looks
 *       plausible.
 * </ul>
 */
class PostgresJournalEncodingTest {

    /**
     * {@code jsonb} normalizes key order and whitespace, so the stored command never comes back
     * byte-identical to what was written. The retry comparison must therefore be structural — and a
     * spurious mismatch is not a benign false alarm, it is read as "another writer owns this seq".
     */
    @Test
    void jsonEqualsIgnoresKeyOrderAndWhitespaceTheWayJsonbDoes() {
        assertTrue(PostgresJournal.jsonEquals("{\"a\":1,\"b\":2}", "{\"b\":2,\"a\":1}"),
                "jsonb reorders keys — a byte compare would report a spurious mismatch here, and "
                        + "append reads a mismatch as a fencing failure");
        assertTrue(PostgresJournal.jsonEquals("{\"a\": 1}", "{\"a\":1}"),
                "whitespace is likewise not preserved by jsonb");
        assertTrue(PostgresJournal.jsonEquals(
                        "{\"@type\":\"ChooseFaction\",\"player\":\"player1\",\"faction\":\"TERRAN\"}",
                        "{\"faction\":\"TERRAN\",\"player\":\"player1\",\"@type\":\"ChooseFaction\"}"),
                "the realistic shape: a command envelope whose keys came back in a different order");
    }

    @Test
    void jsonEqualsStillDistinguishesGenuinelyDifferentCommands() {
        assertFalse(PostgresJournal.jsonEquals("{\"a\":1}", "{\"a\":2}"),
                "a different value must compare unequal — this is what catches a real second writer");
        assertFalse(PostgresJournal.jsonEquals(
                "{\"@type\":\"ChooseFaction\",\"player\":\"player1\"}",
                "{\"@type\":\"ChooseFaction\",\"player\":\"player2\"}"));
        assertFalse(PostgresJournal.jsonEquals("{\"a\":1}", "{\"a\":1,\"b\":2}"),
                "an extra component must compare unequal — nesting depth is not the only difference "
                        + "that matters");
        assertFalse(PostgresJournal.jsonEquals("{\"a\":\"1\"}", "{\"a\":1}"),
                "a string is not a number, even where JSON text would look similar");
    }

    @Test
    void jsonEqualsFailsLoudlyOnMalformedStoredJson() {
        // Not a silent false: unparseable data read back from a jsonb column means something is
        // badly wrong, and quietly reporting "different command" would turn it into a fencing
        // failure — a confidently wrong diagnosis of a completely unrelated problem.
        assertThrows(IllegalStateException.class,
                () -> PostgresJournal.jsonEquals("{not json", "{\"a\":1}"));
    }

    @Test
    void decodeSeedRoundTripsPlayersInOrderTheRulesetAndTheSeed() {
        List<PlayerId> players = List.of(new PlayerId("zerg"), new PlayerId("protoss"), new PlayerId("terran"));
        Ruleset ruleset = new Ruleset(true, HashTreePSet.from(List.of(Variant.values()[0])));

        Journal.Seed decoded = PostgresJournal.decodeSeed(
                "[\"zerg\",\"protoss\",\"terran\"]", RulesetCodec.encode(ruleset).toString(), 777L);

        assertEquals(players, List.copyOf(decoded.players()),
                "players must decode in the exact stored order — GameState.newGame derives turn "
                        + "order from it, so a reordering rebuilds a different game entirely");
        assertEquals(true, decoded.ruleset().broodWar());
        assertEquals(ruleset.variants(), decoded.ruleset().variants());
        assertEquals(777L, decoded.seed());
    }

    @Test
    void decodeSeedHandlesAnEmptyVariantSetAndABaseRuleset() {
        Ruleset base = new Ruleset(false, HashTreePSet.empty());

        Journal.Seed decoded = PostgresJournal.decodeSeed(
                "[\"player1\",\"player2\"]", RulesetCodec.encode(base).toString(), -1L);

        assertEquals(List.of(new PlayerId("player1"), new PlayerId("player2")), List.copyOf(decoded.players()));
        assertTrue(decoded.ruleset().variants().isEmpty());
        assertEquals(-1L, decoded.seed(), "a negative seed must survive the bigint round trip");
    }

    /** The seed is what everything else is anchored on, so a decode of it must never half-succeed. */
    @Test
    void decodeSeedRejectsMalformedStoredJson() {
        assertThrows(IllegalStateException.class,
                () -> PostgresJournal.decodeSeed("[not json", "{\"broodWar\":false,\"variants\":[]}", 1L));
        assertThrows(RuntimeException.class,
                () -> PostgresJournal.decodeSeed("[\"player1\"]", "{\"broodWar\":\"maybe\"}", 1L));
    }

    /** Seat order really is significant — asserted so nobody "simplifies" players into a set. */
    @Test
    void aReorderedPlayerArrayDecodesToADifferentSeed() {
        String ruleset = RulesetCodec.encode(new Ruleset(false, HashTreePSet.empty())).toString();

        Journal.Seed first = PostgresJournal.decodeSeed("[\"player1\",\"player2\"]", ruleset, 1L);
        Journal.Seed reversed = PostgresJournal.decodeSeed("[\"player2\",\"player1\"]", ruleset, 1L);

        assertEquals(TreePVector.from(List.of(new PlayerId("player1"), new PlayerId("player2"))), first.players());
        assertFalse(first.players().equals(reversed.players()),
                "if this ever passes, players is being treated as unordered and the fold is unsound");
    }
}
