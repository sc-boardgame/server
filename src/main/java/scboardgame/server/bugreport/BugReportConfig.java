package scboardgame.server.bugreport;

import java.net.URI;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Where — and whether — {@code POST /api/bug-report} files a GitHub issue, read from the process
 * environment. Same idiom as {@link scboardgame.server.bootstrap.GameConfig} and {@link
 * scboardgame.server.persistence.PersistenceConfig}: a pure record built by {@link #fromMap(Map)},
 * because a JVM cannot portably mutate its own process environment and every config test would
 * otherwise have to.
 *
 * <h2>Disabled is a state, not a failure</h2>
 *
 * With {@link #REPO} or {@link #TOKEN} missing or blank the feature is simply <b>off</b>: {@link
 * #enabled()} is {@code false}, {@code GET /api/bug-report/config} reports {@code
 * {"enabled":false}} so a client can hide the tab, and {@code POST /api/bug-report} answers 503.
 * Nothing throws, nothing is logged as an error, and — importantly — a server with no bug-report
 * configuration starts and behaves exactly as it did before this feature existed. That is the
 * common case (every dev loop, every test), so it must be the cheap, quiet one.
 *
 * <p>A <em>present but malformed</em> {@link #REPO} is different and does throw at startup, naming
 * the variable, on this codebase's standing "fail fast rather than come up half-configured" rule
 * (compare {@code GameConfig.parsePlayers}). An operator who set the variable is standing right
 * there; silently reporting {@code enabled:false} at them would send them hunting.
 *
 * <h2>The token</h2>
 *
 * {@link Destination#token()} is a bearer credential for somebody's GitHub account. It exists in
 * exactly two places at runtime: this record, and the {@code Authorization} header {@link
 * HttpGitHubIssues} builds. It is never in a response, never in an issue body, never in a log line
 * — {@link Destination#toString()} redacts it (a record's generated {@code toString} would print
 * every component verbatim, and configuration is the sort of thing that gets logged at startup),
 * and {@link Redaction} scrubs it defensively from anything GitHub itself sends back.
 */
public record BugReportConfig(Optional<Destination> destination) {

    /** {@code owner/repo}, or a full {@code https://github.com/owner/repo} URL. Blank ⇒ disabled. */
    public static final String REPO = "SC_BUGREPORT_GITHUB_REPO";

    /** The personal access token issues are created with. Blank ⇒ disabled. */
    public static final String TOKEN = "SC_BUGREPORT_GITHUB_TOKEN";

    /**
     * Overrides the GitHub REST base URL. Not part of the operator-facing contract — it exists so
     * the endpoint's tests (and a manual end-to-end check) can point at a local stub instead of
     * creating real issues in somebody's repository. Defaults to {@link #DEFAULT_API_BASE_URL}.
     */
    public static final String API_BASE_URL = "SC_BUGREPORT_GITHUB_API_BASE_URL";

    /** GitHub's public REST endpoint. */
    public static final String DEFAULT_API_BASE_URL = "https://api.github.com";

    /**
     * What GitHub itself accepts for an owner or repository name. Deliberately strict: this string
     * is interpolated into a request URI, so anything that could carry a {@code /}, a {@code ?} or
     * a {@code #} past this point could retarget the request at a different resource entirely.
     */
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9._-]{1,100}");

    /** A configured, usable destination — present exactly when the feature is enabled. */
    public record Destination(String owner, String repo, String token, String apiBaseUrl) {

        /** {@code <apiBaseUrl>/repos/<owner>/<repo>/issues} — where an issue is POSTed. */
        public URI issuesUri() {
            return URI.create(apiBaseUrl + "/repos/" + owner + "/" + repo + "/issues");
        }

        /** {@code <apiBaseUrl>/repos/<owner>/<repo>}. */
        public URI repositoryUri() {
            return URI.create(apiBaseUrl + "/repos/" + owner + "/" + repo);
        }

        /** {@code <owner>/<repo>} — safe to log and to put in an error message. */
        public String slug() {
            return owner + "/" + repo;
        }

        /**
         * Redacts {@link #token}. Always present as a fixed marker rather than omitted, so a reader
         * cannot mistake "redacted" for "not configured" — the same discipline {@code
         * PersistenceConfig.toString} applies to the database password.
         */
        @Override
        public String toString() {
            return "Destination[" + slug() + ", token=<redacted>, apiBaseUrl=" + apiBaseUrl + "]";
        }
    }

    /** The feature is on exactly when a destination was configured. */
    public boolean enabled() {
        return destination.isPresent();
    }

    /** The off state — no repository, no token, no GitHub call ever attempted. */
    public static BugReportConfig disabled() {
        return new BugReportConfig(Optional.empty());
    }

    /** Reads configuration from the real process environment ({@link System#getenv()}). */
    public static BugReportConfig fromEnvironment() {
        return fromMap(System.getenv());
    }

    /**
     * Reads configuration from an arbitrary {@code Map} standing in for the environment.
     *
     * @throws IllegalStateException if {@link #REPO} is present and non-blank but is neither
     *         {@code owner/repo} nor a {@code https://github.com/owner/repo} URL, or if {@link
     *         #API_BASE_URL} is present and is not an absolute {@code http}/{@code https} URL.
     *         A <em>missing</em> variable is never an error — that is just "disabled".
     */
    public static BugReportConfig fromMap(Map<String, String> env) {
        Optional<String> rawRepo = value(env, REPO);
        Optional<String> token = value(env, TOKEN);
        if (rawRepo.isEmpty() || token.isEmpty()) {
            return disabled();
        }
        String[] ownerAndRepo = parseRepo(rawRepo.get());
        String apiBaseUrl = value(env, API_BASE_URL).map(BugReportConfig::parseApiBaseUrl)
                .orElse(DEFAULT_API_BASE_URL);
        return new BugReportConfig(Optional.of(
                new Destination(ownerAndRepo[0], ownerAndRepo[1], token.get(), apiBaseUrl)));
    }

    /** Treats blank as absent — an empty string is how some container orchestration surfaces "unset". */
    private static Optional<String> value(Map<String, String> env, String key) {
        return Optional.ofNullable(env.get(key)).map(String::trim).filter(s -> !s.isEmpty());
    }

    /**
     * Accepts both spellings an operator plausibly pastes: the short {@code owner/repo} form, and
     * whatever is in the browser's address bar — {@code https://github.com/owner/repo}, with or
     * without a trailing {@code /}, a {@code .git} suffix, or a {@code git@github.com:owner/repo}
     * clone line. Anything else is rejected by name rather than half-understood.
     */
    private static String[] parseRepo(String raw) {
        String path = raw;
        int scheme = path.indexOf("://");
        if (scheme >= 0) {
            int firstSlash = path.indexOf('/', scheme + 3);
            path = firstSlash < 0 ? "" : path.substring(firstSlash + 1);
        } else if (path.toLowerCase(Locale.ROOT).startsWith("git@")) {
            int colon = path.indexOf(':');
            path = colon < 0 ? "" : path.substring(colon + 1);
        }
        // Strip a trailing "/", a ".git" clone suffix, and any query/fragment a copied URL carried.
        path = path.split("[?#]", 2)[0];
        while (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        if (path.toLowerCase(Locale.ROOT).endsWith(".git")) {
            path = path.substring(0, path.length() - ".git".length());
        }

        String[] parts = path.split("/", -1);
        if (parts.length != 2 || !NAME.matcher(parts[0]).matches() || !NAME.matcher(parts[1]).matches()) {
            throw new IllegalStateException(
                    REPO + "=\"" + raw + "\" is not a GitHub repository — expected \"owner/repo\" or "
                            + "\"https://github.com/owner/repo\". Leave it unset to turn bug reporting off.");
        }
        return parts;
    }

    private static String parseApiBaseUrl(String raw) {
        String trimmed = raw;
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(API_BASE_URL + "=\"" + raw + "\" is not a valid URL", e);
        }
        String protocol = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!uri.isAbsolute() || uri.getHost() == null || !(protocol.equals("http") || protocol.equals("https"))) {
            throw new IllegalStateException(
                    API_BASE_URL + "=\"" + raw + "\" must be an absolute http(s) URL, e.g. "
                            + DEFAULT_API_BASE_URL);
        }
        return trimmed;
    }
}
