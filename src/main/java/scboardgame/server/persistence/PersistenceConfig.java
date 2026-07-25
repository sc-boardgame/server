package scboardgame.server.persistence;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The server's persistence configuration, read from the {@code SCBG_*} environment variables
 * (persistence/plan.md §8). {@link Mode#MEMORY} is the default when {@code SCBG_PERSISTENCE} is
 * unset — an exit criterion of P1: the existing test suite and the local dev loop never need a
 * database (plan.md §6 decision 5), and nothing about this record's construction ever opens a
 * connection.
 *
 * <p>{@link #fromEnvironment()} is what {@code ServerMain} calls in production. {@link
 * #fromMap(Map)} is a test seam: a JVM cannot portably mutate its own process environment (there is
 * no public, cross-platform {@code System.setenv}), so config tests that need to vary {@code
 * SCBG_*} values construct a {@code Map} instead of actually setting environment variables.
 */
public record PersistenceConfig(
        Mode mode,
        String url,
        String user,
        String password,
        Optional<UUID> gameId,
        boolean migrate,
        int statementTimeoutMs) {

    /** {@code memory} | {@code file} | {@code postgres} — {@link #MEMORY} is the default. */
    public enum Mode { MEMORY, FILE, POSTGRES }

    private static final String PERSISTENCE = "SCBG_PERSISTENCE";
    private static final String DB_URL = "SCBG_DB_URL";
    private static final String DB_USER = "SCBG_DB_USER";
    private static final String DB_PASSWORD = "SCBG_DB_PASSWORD";
    private static final String GAME_ID = "SCBG_GAME_ID";
    private static final String DB_MIGRATE = "SCBG_DB_MIGRATE";

    /**
     * The default {@code statement_timeout}, in ms, applied to every pooled connection. Read by
     * {@link Database#open} from {@link #statementTimeoutMs()} — it is genuinely in effect, not
     * decorative. (It briefly was decorative: {@code Database} hardcoded its own constant while this
     * component printed in {@code toString()} as though it were being honored, so a reader tuning it
     * would have seen the log line change and the behavior not. The value is now threaded through.)
     *
     * <p>Not currently settable from the environment — there is no {@code SCBG_*} variable for it —
     * because nothing has needed to vary it yet. Tests construct the record directly.
     */
    private static final int DEFAULT_STATEMENT_TIMEOUT_MS = 5000;

    /**
     * Redacts {@link #password} — a record's generated {@code toString} would otherwise print
     * every component verbatim, and this one is logged at startup ({@code ServerMain} prints its
     * configuration once). The password is never absent from the printed form by omission; it is
     * always present as a fixed redaction marker, so a reader can't mistake "redacted" for "empty".
     */
    @Override
    public String toString() {
        return "PersistenceConfig[mode=" + mode
                + ", url=" + url
                + ", user=" + user
                + ", password=" + (password == null ? "null" : "<redacted>")
                + ", gameId=" + gameId
                + ", migrate=" + migrate
                + ", statementTimeoutMs=" + statementTimeoutMs
                + "]";
    }

    /** Reads configuration from the real process environment ({@link System#getenv()}). */
    public static PersistenceConfig fromEnvironment() {
        return fromMap(System.getenv());
    }

    /**
     * Reads configuration from an arbitrary {@code Map} standing in for the environment — the test
     * seam {@link #fromEnvironment()} delegates to, since the JVM cannot portably mutate its own
     * process environment.
     *
     * @throws IllegalStateException if {@code SCBG_PERSISTENCE=postgres} and {@code SCBG_DB_URL}
     *         is missing — fails fast, naming the missing variable, rather than surfacing as a
     *         {@code NullPointerException} three layers down inside {@code Database.open}.
     */
    public static PersistenceConfig fromMap(Map<String, String> env) {
        Mode mode = parseMode(env.get(PERSISTENCE));
        String url = env.get(DB_URL);
        String user = env.get(DB_USER);
        String password = env.get(DB_PASSWORD);
        boolean migrate = parseBoolean(env.get(DB_MIGRATE), false);
        Optional<UUID> gameId = Optional.ofNullable(env.get(GAME_ID)).map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(UUID::fromString);

        if (mode == Mode.POSTGRES && (url == null || url.isBlank())) {
            throw new IllegalStateException(
                    "SCBG_PERSISTENCE=postgres requires " + DB_URL + " to be set (persistence/plan.md §8) "
                            + "— it names the JDBC connection string, e.g. "
                            + "jdbc:postgresql://postgres:5432/scboardgame");
        }

        return new PersistenceConfig(mode, url, user, password, gameId, migrate, DEFAULT_STATEMENT_TIMEOUT_MS);
    }

    private static Mode parseMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return Mode.MEMORY;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "memory" -> Mode.MEMORY;
            case "file" -> Mode.FILE;
            case "postgres" -> Mode.POSTGRES;
            default -> throw new IllegalStateException(
                    "unrecognized " + PERSISTENCE + "=\"" + raw + "\" — expected one of "
                            + "memory | file | postgres (persistence/plan.md §8)");
        };
    }

    private static boolean parseBoolean(String raw, boolean whenAbsent) {
        if (raw == null || raw.isBlank()) {
            return whenAbsent;
        }
        return Boolean.parseBoolean(raw.trim());
    }
}
