package scboardgame.server.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import engine.state.PlayerId;
import engine.state.Variant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@link GameConfig}'s parsing and its refusals, exercised through {@link GameConfig#fromMap} — the
 * seam that exists because a JVM cannot portably mutate its own process environment (the same
 * reason {@code PersistenceConfig.fromMap} exists). Needs no Docker, no database and no server.
 *
 * <p>The refusal cases carry as much weight as the happy path here. Every one of them describes a
 * container that would otherwise come up <em>looking</em> healthy while serving something nobody
 * asked for: the wrong roster, an unreproducible seed, a seat whose token authorizes a different
 * player. A green readiness probe on a wrong game is the failure mode this class exists to prevent.
 */
class GameConfigTest {

    private static final String TOKEN_A = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
    private static final String TOKEN_B = "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB";
    private static final String TOKEN_C = "CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC";

    /** The roster/ruleset/seed triple, which {@link GameConfig} requires to be set together. */
    private static Map<String, String> gameOf(String players) {
        return Map.of(GameConfig.PLAYERS, players,
                GameConfig.RULESET, "{\"broodWar\":false,\"variants\":[]}",
                GameConfig.SEED, "4242");
    }

    // --- the default: an empty environment must reproduce today's behavior exactly -------------

    @Test
    void anEmptyEnvironmentConfiguresNothing() {
        GameConfig config = GameConfig.fromMap(Map.of());

        assertFalse(config.hasGameOverrides(), "an unconfigured server must fall back to the "
                + "hardcoded two-player base game — this is what keeps `./gradlew run` and the whole "
                + "pre-existing test suite behaving as though this class did not exist");
        assertTrue(config.players().isEmpty());
        assertTrue(config.ruleset().isEmpty());
        assertTrue(config.seed().isEmpty());
        assertTrue(config.seatTokens().isEmpty());
        assertFalse(config.corsEnabled());
        assertEquals(List.of(), config.corsAllowedOrigins());
    }

    @Test
    void blankValuesAreTreatedAsAbsentRatherThanAsMalformed() {
        // An empty string is how several container orchestrators surface "unset" — Compose's
        // `SCBG_GAME_ID: ${SCBG_GAME_ID:-}` produces exactly this. Treating it as a parse error
        // would break the documented "leave it unset" workflow.
        GameConfig config = GameConfig.fromMap(Map.of(
                GameConfig.PLAYERS, "   ",
                GameConfig.SEED, "",
                GameConfig.CORS_ALLOWED_ORIGINS, ""));

        assertFalse(config.hasGameOverrides());
        assertFalse(config.corsEnabled());
    }

    // --- roster / ruleset / seed ----------------------------------------------------------------

    @Test
    void aFullGameConfigurationIsParsedInSeatOrder() {
        GameConfig config = GameConfig.fromMap(Map.of(
                GameConfig.PLAYERS, "player1,player2,player3",
                GameConfig.RULESET, "{\"broodWar\":true,\"variants\":[]}",
                GameConfig.SEED, "-9007199254740993"));

        assertTrue(config.hasGameOverrides());
        assertEquals(List.of(new PlayerId("player1"), new PlayerId("player2"), new PlayerId("player3")),
                config.players().orElseThrow(),
                "seat order is load-bearing — it is the turn order the engine folds against");
        assertTrue(config.ruleset().orElseThrow().broodWar());
        assertEquals(-9007199254740993L, config.seed().orElseThrow(),
                "the seed must survive as a full int64, not be narrowed through a double");
    }

    @Test
    void surroundingWhitespaceInTheRosterIsTolerated() {
        GameConfig config = GameConfig.fromMap(Map.of(
                GameConfig.PLAYERS, " player1 , player2 ",
                GameConfig.RULESET, "{\"broodWar\":false,\"variants\":[]}",
                GameConfig.SEED, "1"));

        assertEquals(List.of(new PlayerId("player1"), new PlayerId("player2")), config.players().orElseThrow());
    }

    @Test
    void rulesetVariantsAreDecodedByTheSameCodecTheAdminEndpointUses() {
        Variant variant = Variant.values()[0];
        GameConfig config = GameConfig.fromMap(Map.of(
                GameConfig.PLAYERS, "player1,player2",
                GameConfig.RULESET, "{\"broodWar\":false,\"variants\":[\"" + variant.name() + "\"]}",
                GameConfig.SEED, "7"));

        assertTrue(config.ruleset().orElseThrow().variants().contains(variant),
                "the env form and POST /admin/bootstrap must not drift into two different notions "
                        + "of a ruleset — they share RulesetCodec for exactly this reason");
    }

    @Test
    void aRulesetTheEngineCannotPlayIsRefused() {
        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> GameConfig.fromMap(Map.of(
                        GameConfig.PLAYERS, "player1,player2,player3",
                        GameConfig.RULESET, "{\"broodWar\":true,\"variants\":[\"TEAM_PLAY\"]}",
                        GameConfig.SEED, "7")));
        assertTrue(thrown.getMessage().contains("TEAM_PLAY needs four or six players"), thrown.getMessage());
    }

    @Test
    void aPartialGameConfigurationIsRefused() {
        // The dangerous one: a roster with no seed would provision the manager's players into a
        // game with a random seed — right seats, wrong game, and nothing anywhere would say so.
        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> GameConfig.fromMap(Map.of(GameConfig.PLAYERS, "player1,player2")));
        assertTrue(thrown.getMessage().contains(GameConfig.SEED), thrown.getMessage());
        assertTrue(thrown.getMessage().contains(GameConfig.RULESET), thrown.getMessage());
    }

    @Test
    void aSingleSeatRosterIsRefused() {
        assertThrows(IllegalStateException.class, () -> GameConfig.fromMap(gameOf("player1")));
    }

    @Test
    void aDuplicateSeatIsRefused() {
        // Two identical PlayerIds would collapse to one seat in InMemorySeats.mint and produce a
        // game with fewer seats than the manager recorded.
        assertThrows(IllegalStateException.class, () -> GameConfig.fromMap(gameOf("player1,player1")));
    }

    @Test
    void anEmptySeatNameIsRefused() {
        assertThrows(IllegalStateException.class, () -> GameConfig.fromMap(gameOf("player1,,player3")));
    }

    @Test
    void aMalformedRulesetNamesTheVariable() {
        IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> GameConfig.fromMap(Map.of(
                GameConfig.PLAYERS, "player1,player2",
                GameConfig.RULESET, "{not json",
                GameConfig.SEED, "1")));
        assertTrue(thrown.getMessage().contains(GameConfig.RULESET), thrown.getMessage());
    }

    @Test
    void anUnknownVariantIsRefusedRatherThanIgnored() {
        assertThrows(IllegalStateException.class, () -> GameConfig.fromMap(Map.of(
                GameConfig.PLAYERS, "player1,player2",
                GameConfig.RULESET, "{\"broodWar\":false,\"variants\":[\"NOT_A_REAL_VARIANT\"]}",
                GameConfig.SEED, "1")));
    }

    @Test
    void aNonNumericSeedNamesTheVariable() {
        IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> GameConfig.fromMap(Map.of(
                GameConfig.PLAYERS, "player1,player2",
                GameConfig.RULESET, "{\"broodWar\":false,\"variants\":[]}",
                GameConfig.SEED, "4242.5")));
        assertTrue(thrown.getMessage().contains(GameConfig.SEED), thrown.getMessage());
    }

    // --- seat tokens ----------------------------------------------------------------------------

    @Test
    void seatTokensAreParsedAndBoundToTheirSeats() {
        GameConfig config = GameConfig.fromMap(Map.of(
                GameConfig.PLAYERS, "player1,player2",
                GameConfig.RULESET, "{\"broodWar\":false,\"variants\":[]}",
                GameConfig.SEED, "1",
                GameConfig.SEAT_TOKENS, "player1=" + TOKEN_A + ",player2=" + TOKEN_B));

        Map<PlayerId, String> tokens = config.seatTokens().orElseThrow();
        assertEquals(TOKEN_A, tokens.get(new PlayerId("player1")));
        assertEquals(TOKEN_B, tokens.get(new PlayerId("player2")));
    }

    @Test
    void aTokenEndingInBase64PaddingSurvivesIntact() {
        // THE parsing rule that matters: split each entry on its FIRST '=' only. Splitting on every
        // '=' would silently truncate a padded base64 token, and the symptom would be a 401 on a
        // token that looks correct in the manager's Secret.
        String padded = "c29tZS10b2tlbi12YWx1ZQ==";
        GameConfig config = GameConfig.fromMap(Map.of(
                GameConfig.PLAYERS, "player1,player2",
                GameConfig.RULESET, "{\"broodWar\":false,\"variants\":[]}",
                GameConfig.SEED, "1",
                GameConfig.SEAT_TOKENS, "player1=" + padded + ",player2=" + TOKEN_B));

        assertEquals(padded, config.seatTokens().orElseThrow().get(new PlayerId("player1")));
    }

    @Test
    void aSeatWithNoTokenIsRefused() {
        IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> GameConfig.fromMap(Map.of(
                GameConfig.PLAYERS, "player1,player2,player3",
                GameConfig.RULESET, "{\"broodWar\":false,\"variants\":[]}",
                GameConfig.SEED, "1",
                GameConfig.SEAT_TOKENS, "player1=" + TOKEN_A + ",player2=" + TOKEN_B)));
        assertTrue(thrown.getMessage().contains("player3"), thrown.getMessage());
    }

    @Test
    void aTokenForAnUnknownSeatIsRefused() {
        IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> GameConfig.fromMap(Map.of(
                GameConfig.PLAYERS, "player1,player2",
                GameConfig.RULESET, "{\"broodWar\":false,\"variants\":[]}",
                GameConfig.SEED, "1",
                GameConfig.SEAT_TOKENS,
                "player1=" + TOKEN_A + ",player2=" + TOKEN_B + ",player9=" + TOKEN_C)));
        assertTrue(thrown.getMessage().contains("player9"), thrown.getMessage());
    }

    @Test
    void seatTokensWithoutARosterAreRefused() {
        assertThrows(IllegalStateException.class, () -> GameConfig.fromMap(
                Map.of(GameConfig.SEAT_TOKENS, "player1=" + TOKEN_A)));
    }

    @Test
    void aMalformedSeatTokenEntryIsRefused() {
        assertThrows(IllegalStateException.class, () -> GameConfig.fromMap(Map.of(
                GameConfig.PLAYERS, "player1,player2",
                GameConfig.RULESET, "{\"broodWar\":false,\"variants\":[]}",
                GameConfig.SEED, "1",
                GameConfig.SEAT_TOKENS, "player1" + TOKEN_A)));
    }

    @Test
    void toStringRedactsTheTokensButKeepsTheSeatNames() {
        // This record is logged at startup. A generated record toString would print every token
        // verbatim into the container log, which is precisely what injecting them was meant to avoid.
        GameConfig config = GameConfig.fromMap(Map.of(
                GameConfig.PLAYERS, "player1,player2",
                GameConfig.RULESET, "{\"broodWar\":false,\"variants\":[]}",
                GameConfig.SEED, "1",
                GameConfig.SEAT_TOKENS, "player1=" + TOKEN_A + ",player2=" + TOKEN_B));

        String printed = config.toString();
        assertFalse(printed.contains(TOKEN_A), "a seat token leaked into toString: " + printed);
        assertFalse(printed.contains(TOKEN_B), "a seat token leaked into toString: " + printed);
        assertTrue(printed.contains("player1"), printed);
        assertTrue(printed.contains("<redacted>"), printed);
    }

    // --- CORS origins ----------------------------------------------------------------------------

    @Test
    void originsAreSplitAndTrimmed() {
        GameConfig config = GameConfig.fromMap(Map.of(GameConfig.CORS_ALLOWED_ORIGINS,
                "https://play.apps.example.com, https://manager.apps.example.com"));

        assertTrue(config.corsEnabled());
        assertEquals(List.of("https://play.apps.example.com", "https://manager.apps.example.com"),
                config.corsAllowedOrigins());
    }

    @Test
    void aWildcardOriginIsRefused() {
        // Never `*`: the API is credentialed by an Authorization header, so a wildcard would let
        // any page on the internet drive a seat whose token leaked.
        assertThrows(IllegalStateException.class,
                () -> GameConfig.fromMap(Map.of(GameConfig.CORS_ALLOWED_ORIGINS, "*")));
    }

    @Test
    void anOriginWithoutASchemeIsRefused() {
        // "play.apps.example.com" never matches a browser's Origin header, which always carries a
        // scheme — it would produce a release that looks configured and blocks every request.
        assertThrows(IllegalStateException.class, () -> GameConfig.fromMap(
                Map.of(GameConfig.CORS_ALLOWED_ORIGINS, "play.apps.example.com")));
    }

    @Test
    void aReplayServerIsAskedForByName() {
        assertFalse(GameConfig.fromMap(Map.of()).replayOnly());
        assertTrue(GameConfig.fromMap(Map.of("SCBG_REPLAY_ONLY", "true")).replayOnly());
    }
}
