package scboardgame.server.bootstrap;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import engine.state.PlayerId;
import engine.state.Ruleset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import scboardgame.server.clock.ClockConfig;
import scboardgame.server.codec.DecodeError;
import scboardgame.server.codec.OutboundJson;
import scboardgame.server.codec.RulesetCodec;

/**
 * The <em>game's</em> configuration read from the {@code SCBG_*} environment — the roster, ruleset,
 * seed, injected seat tokens and CORS allow-list a manager sets on a container, as distinct from
 * {@code persistence.PersistenceConfig}, which owns where the game is <em>stored</em>. Together the
 * two are the whole container-facing surface described in
 * {@code manager/docs/implementation/contracts.md} §2.1–§2.3.
 *
 * <p><b>Every field is optional, and every default reproduces the pre-existing behavior exactly.</b>
 * An empty environment yields {@code players/ruleset/seed/seatTokens} all absent and an empty
 * origins list, which means {@code Bootstrap.twoPlayerBaseGame}, a {@code System.nanoTime()} seed,
 * {@code InMemorySeats.mint}, and no CORS headers — i.e. {@code ./gradlew run} and the entire
 * pre-existing test suite behave as though this class did not exist. That is asserted by tests, not
 * left to inspection.
 *
 * <p>{@link #fromMap(Map)} is the seam every test uses: a JVM cannot portably mutate its own process
 * environment, so config tests build a {@code Map} instead of setting real variables. {@link
 * #fromEnvironment()} is the single production caller. Same idiom as {@link
 * scboardgame.server.persistence.PersistenceConfig}, deliberately — one config-reading pattern in
 * this codebase, not two.
 *
 * <h2>Why the roster is all-or-nothing with the ruleset and seed</h2>
 *
 * A container that read {@code SCBG_PLAYERS} but ignored an absent {@code SCBG_SEED} would provision
 * the manager's roster into a game with a random seed — reproducible for nobody, and silently
 * different from what the manager recorded. Each of the three is independently optional here
 * <em>only</em> because {@link #hasGameOverrides()} makes "some but not all were set" visible to the
 * caller, which turns it into a startup failure rather than a half-configured game.
 */
public record GameConfig(
        Optional<List<PlayerId>> players,
        Optional<Ruleset> ruleset,
        OptionalLong seed,
        Optional<Map<PlayerId, String>> seatTokens,
        List<String> corsAllowedOrigins,
        boolean replayOnly,
        ClockConfig clocks) {

    /** Comma-separated engine {@code PlayerId}s, in seat order — e.g. {@code player1,player2}. */
    public static final String PLAYERS = "SCBG_PLAYERS";

    /** The ruleset as JSON, the same shape {@code POST /admin/bootstrap} accepts. */
    public static final String RULESET = "SCBG_RULESET";

    /** The {@code Rng} seed, as a decimal int64. */
    public static final String SEED = "SCBG_SEED";

    /** {@code player1=<token>,player2=<token>} — see {@link #parseSeatTokens}. */
    public static final String SEAT_TOKENS = "SCBG_SEAT_TOKENS";

    /** Comma-separated origins allowed to call {@code /api/*} cross-origin. Empty ⇒ no CORS at all. */
    public static final String CORS_ALLOWED_ORIGINS = "SCBG_CORS_ALLOWED_ORIGINS";

    /** {@code true} to serve a stored game to be watched, finished or not, and never to change it. */
    public static final String REPLAY_ONLY = "SCBG_REPLAY_ONLY";

    /** Reads configuration from the real process environment ({@link System#getenv()}). */
    public static GameConfig fromEnvironment() {
        return fromMap(System.getenv());
    }

    /**
     * Reads configuration from an arbitrary {@code Map} standing in for the environment.
     *
     * @throws IllegalStateException if a variable is present but malformed, or if the roster,
     *         ruleset and seed are not either all present or all absent. Failing at startup, naming
     *         the variable, beats a container that comes up serving a game nobody asked for.
     */
    public static GameConfig fromMap(Map<String, String> env) {
        Optional<List<PlayerId>> players = value(env, PLAYERS).map(GameConfig::parsePlayers);
        Optional<Ruleset> ruleset = value(env, RULESET).map(GameConfig::parseRuleset);
        OptionalLong seed = value(env, SEED).map(GameConfig::parseSeed).map(OptionalLong::of)
                .orElseGet(OptionalLong::empty);
        Optional<Map<PlayerId, String>> seatTokens = value(env, SEAT_TOKENS).map(GameConfig::parseSeatTokens);
        List<String> origins = value(env, CORS_ALLOWED_ORIGINS)
                .map(GameConfig::parseOrigins)
                .orElseGet(List::of);

        int present = (players.isPresent() ? 1 : 0) + (ruleset.isPresent() ? 1 : 0) + (seed.isPresent() ? 1 : 0);
        if (present != 0 && present != 3) {
            throw new IllegalStateException(
                    "partial game configuration: " + PLAYERS + ", " + RULESET + " and " + SEED
                            + " must be set together or not at all (present: "
                            + (players.isPresent() ? PLAYERS + " " : "")
                            + (ruleset.isPresent() ? RULESET + " " : "")
                            + (seed.isPresent() ? SEED : "")
                            + "). A container configured with a roster but no seed would provision "
                            + "the right players into a game the manager cannot reproduce.");
        }

        ruleset.flatMap(rules -> rules.violation(players.orElseThrow().size())).ifPresent(violation -> {
            throw new IllegalStateException(RULESET + ": " + violation.reason() + " (" + violation.rule() + ")");
        });

        if (seatTokens.isPresent() && players.isEmpty()) {
            throw new IllegalStateException(
                    SEAT_TOKENS + " was set without " + PLAYERS + ". Injected tokens are bound to a "
                            + "roster this container was told to serve; without one there is nothing "
                            + "to bind them to.");
        }
        seatTokens.ifPresent(tokens -> requireRosterMatch(players.orElseThrow(), tokens));

        boolean replayOnly = value(env, REPLAY_ONLY).map(Boolean::parseBoolean).orElse(false);
        return new GameConfig(players, ruleset, seed, seatTokens, origins, replayOnly,
                replayOnly ? ClockConfig.NONE : ClockConfig.fromMap(env));
    }

    /**
     * Redacts the seat tokens: a record's generated {@code toString} prints every component
     * verbatim, and this one is logged at startup. The seat <em>names</em> are safe and useful; the
     * tokens are bearer credentials and are replaced by a fixed marker, so a reader cannot mistake
     * "redacted" for "empty".
     */
    @Override
    public String toString() {
        return "GameConfig[players=" + players.map(GameConfig::leaderNames).orElse("<default>")
                + ", ruleset=" + ruleset.map(Object::toString).orElse("<default>")
                + ", seed=" + (seed.isPresent() ? String.valueOf(seed.getAsLong()) : "<random>")
                + ", seatTokens=" + seatTokens.map(t -> leaderNames(List.copyOf(t.keySet())) + " <redacted>")
                        .orElse("<minted>")
                + ", corsAllowedOrigins=" + corsAllowedOrigins
                + ", replayOnly=" + replayOnly
                + ", clocks=" + clocks
                + "]";
    }

    /**
     * Whether this configuration names a game to provision, as opposed to leaving the server to its
     * built-in two-player default. All three of roster/ruleset/seed, by {@link #fromMap}'s
     * all-or-nothing rule.
     */
    public boolean hasGameOverrides() {
        return players.isPresent();
    }

    /** CORS is on exactly when at least one origin was configured. */
    public boolean corsEnabled() {
        return !corsAllowedOrigins.isEmpty();
    }

    // -- parsing ------------------------------------------------------------------------------

    /** Treats blank as absent — an empty string is how some container orchestration surfaces "unset". */
    private static Optional<String> value(Map<String, String> env, String key) {
        return Optional.ofNullable(env.get(key)).map(String::trim).filter(s -> !s.isEmpty());
    }

    private static List<PlayerId> parsePlayers(String raw) {
        List<PlayerId> players = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String part : raw.split(",", -1)) {
            String leader = part.trim();
            if (leader.isEmpty()) {
                throw new IllegalStateException(
                        PLAYERS + "=\"" + raw + "\" contains an empty seat name — expected a "
                                + "comma-separated list such as \"player1,player2\"");
            }
            if (!seen.add(leader)) {
                throw new IllegalStateException(
                        PLAYERS + "=\"" + raw + "\" names \"" + leader + "\" twice; seats must be distinct");
            }
            players.add(new PlayerId(leader));
        }
        if (players.size() < 2) {
            throw new IllegalStateException(
                    PLAYERS + "=\"" + raw + "\" names " + players.size() + " seat(s); a game needs at least 2");
        }
        return List.copyOf(players);
    }

    private static Ruleset parseRuleset(String raw) {
        JsonNode node;
        try {
            node = OutboundJson.mapper().readTree(raw);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                    RULESET + " is not valid JSON: " + e.getOriginalMessage()
                            + " — expected {\"broodWar\":false,\"variants\":[]}", e);
        }
        try {
            // The same decoder POST /admin/bootstrap uses, so the env form and the HTTP form cannot
            // drift apart into two subtly different notions of a ruleset.
            return RulesetCodec.decode(node);
        } catch (DecodeError e) {
            throw new IllegalStateException(RULESET + ": " + e.getMessage(), e);
        }
    }

    private static long parseSeed(String raw) {
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            throw new IllegalStateException(SEED + "=\"" + raw + "\" is not a valid int64", e);
        }
    }

    /**
     * {@code player1=<token>,player2=<token>}.
     *
     * <p>Split on {@code ,} into entries, then on each entry's <b>first</b> {@code =} only. That
     * second rule is the one that matters: base64 tokens can end in {@code =} padding, and splitting
     * on every {@code =} would silently truncate them. A token may therefore contain {@code =} but
     * never {@code ,} — the manager mints URL-safe base64, the same shape {@code InMemorySeats}
     * produces, which contains neither.
     */
    private static Map<PlayerId, String> parseSeatTokens(String raw) {
        Map<PlayerId, String> tokens = new LinkedHashMap<>();
        for (String entry : raw.split(",", -1)) {
            String trimmed = entry.trim();
            if (trimmed.isEmpty()) {
                throw new IllegalStateException(
                        SEAT_TOKENS + " contains an empty entry — expected \"player1=<token>,player2=<token>\"");
            }
            int split = trimmed.indexOf('=');
            if (split <= 0 || split == trimmed.length() - 1) {
                throw new IllegalStateException(
                        SEAT_TOKENS + " entry \"" + redact(trimmed) + "\" is not <seat>=<token>");
            }
            PlayerId player = new PlayerId(trimmed.substring(0, split).trim());
            String token = trimmed.substring(split + 1);
            if (tokens.putIfAbsent(player, token) != null) {
                throw new IllegalStateException(
                        SEAT_TOKENS + " names seat \"" + player.leader() + "\" twice");
            }
        }
        return Map.copyOf(tokens);
    }

    private static List<String> parseOrigins(String raw) {
        List<String> origins = new ArrayList<>();
        for (String part : raw.split(",", -1)) {
            String origin = part.trim();
            if (origin.isEmpty()) {
                continue;
            }
            if (origin.equals("*")) {
                throw new IllegalStateException(
                        CORS_ALLOWED_ORIGINS + " must not be \"*\": the API is credentialed by an "
                                + "Authorization header, so a wildcard origin would let any page on "
                                + "the internet drive a seat that leaked its token. List the origins "
                                + "explicitly (contracts.md §2.3).");
            }
            if (!origin.startsWith("http://") && !origin.startsWith("https://")) {
                throw new IllegalStateException(
                        CORS_ALLOWED_ORIGINS + " entry \"" + origin + "\" is not an origin — it needs "
                                + "a scheme, e.g. https://play.apps.example.com");
            }
            origins.add(origin);
        }
        return List.copyOf(origins);
    }

    /**
     * Both directions, deliberately: a token for a seat that does not exist is as broken as a seat
     * with no token, and reporting only the first would send an operator round the loop twice.
     */
    private static void requireRosterMatch(List<PlayerId> players, Map<PlayerId, String> tokens) {
        List<PlayerId> missing = players.stream().filter(p -> !tokens.containsKey(p)).toList();
        List<PlayerId> unknown = tokens.keySet().stream().filter(p -> !players.contains(p)).toList();
        if (missing.isEmpty() && unknown.isEmpty()) {
            return;
        }
        StringBuilder message = new StringBuilder(SEAT_TOKENS + " does not match " + PLAYERS + ":");
        if (!missing.isEmpty()) {
            message.append(" no token for ").append(leaderNames(missing)).append(';');
        }
        if (!unknown.isEmpty()) {
            message.append(" token for unknown seat(s) ").append(leaderNames(unknown)).append(';');
        }
        message.append(" every seat must have exactly one token.");
        throw new IllegalStateException(message.toString());
    }

    private static String leaderNames(List<PlayerId> players) {
        return players.stream().map(PlayerId::leader).toList().toString();
    }

    /** Keeps a malformed-entry message from echoing what may well be a real token back into the log. */
    private static String redact(String entry) {
        return entry.length() <= 8 ? entry : entry.substring(0, 8) + "…";
    }
}
