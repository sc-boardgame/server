package scboardgame.server.bugreport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@link BugReportConfig#fromMap} — the same seam every other config in this codebase uses, for the
 * same reason: a JVM cannot portably mutate its own process environment, so a test that needs to
 * vary {@code SC_BUGREPORT_*} builds a {@code Map} instead of setting real variables.
 *
 * <p>The case worth the most here is <b>disabled</b>. It is the state every dev loop, every CI run
 * and every other test in this suite is in, and the feature's whole design rests on it being quiet,
 * cheap and exception-free rather than a failure that happens to be caught somewhere.
 */
class BugReportConfigTest {

    private static final String TOKEN = "ghp_exampleTokenValueNotReal";

    @Test
    void bothVariablesSetEnablesTheFeatureAndParsesTheShortRepoSpelling() {
        BugReportConfig config = BugReportConfig.fromMap(env("acme/widgets", TOKEN));

        assertTrue(config.enabled());
        BugReportConfig.Destination destination = config.destination().orElseThrow();
        assertEquals("acme", destination.owner());
        assertEquals("widgets", destination.repo());
        assertEquals(TOKEN, destination.token());
        assertEquals("acme/widgets", destination.slug());
        assertEquals(BugReportConfig.DEFAULT_API_BASE_URL, destination.apiBaseUrl());
    }

    /**
     * Both spellings an operator plausibly pastes must land on the same destination — the short
     * form from memory, and whatever was in the browser's address bar or the clone dialog.
     */
    @ParameterizedTest
    @ValueSource(strings = {
        "acme/widgets",
        "https://github.com/acme/widgets",
        "https://github.com/acme/widgets/",
        "https://github.com/acme/widgets.git",
        "http://github.com/acme/widgets",
        "https://github.com/acme/widgets?tab=readme",
        "git@github.com:acme/widgets.git",
        "  acme/widgets  ",
    })
    void everyAcceptedRepoSpellingYieldsTheSameOwnerAndRepo(String spelling) {
        BugReportConfig.Destination destination =
                BugReportConfig.fromMap(env(spelling, TOKEN)).destination().orElseThrow();

        assertEquals("acme", destination.owner(), spelling);
        assertEquals("widgets", destination.repo(), spelling);
    }

    @Test
    void theIssuesUriIsBuiltFromTheBaseUrlOwnerAndRepo() {
        Map<String, String> env = env("acme/widgets", TOKEN);
        env.put(BugReportConfig.API_BASE_URL, "http://127.0.0.1:9999/");

        BugReportConfig.Destination destination =
                BugReportConfig.fromMap(env).destination().orElseThrow();

        assertEquals("http://127.0.0.1:9999", destination.apiBaseUrl(),
                "a trailing slash must be normalized away, or every URI would carry a double slash");
        assertEquals("http://127.0.0.1:9999/repos/acme/widgets/issues",
                destination.issuesUri().toString());
    }

    // -- disabled is a state, not a failure ----------------------------------------------------

    @Test
    void anEmptyEnvironmentDisablesTheFeatureWithoutThrowing() {
        BugReportConfig config = BugReportConfig.fromMap(Map.of());

        assertFalse(config.enabled());
        assertTrue(config.destination().isEmpty());
    }

    @Test
    void aMissingRepoDisablesTheFeatureEvenWithATokenPresent() {
        Map<String, String> env = new HashMap<>();
        env.put(BugReportConfig.TOKEN, TOKEN);

        assertFalse(BugReportConfig.fromMap(env).enabled());
    }

    @Test
    void aMissingTokenDisablesTheFeatureEvenWithARepoPresent() {
        Map<String, String> env = new HashMap<>();
        env.put(BugReportConfig.REPO, "acme/widgets");

        assertFalse(BugReportConfig.fromMap(env).enabled());
    }

    /**
     * An empty string is how several container orchestrators surface "unset", so blank has to mean
     * absent — otherwise a chart that always sets the variable would enable the feature with an
     * empty credential and fail on the first report instead of never offering the tab.
     */
    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "\t", "\n"})
    void aBlankRepoOrABlankTokenDisablesTheFeature(String blank) {
        assertFalse(BugReportConfig.fromMap(env(blank, TOKEN)).enabled(),
                "a blank " + BugReportConfig.REPO + " must read as unset");
        assertFalse(BugReportConfig.fromMap(env("acme/widgets", blank)).enabled(),
                "a blank " + BugReportConfig.TOKEN + " must read as unset");
    }

    @Test
    void disabledIsAlsoConstructibleDirectly() {
        assertFalse(BugReportConfig.disabled().enabled());
    }

    // -- present but wrong is a startup failure, naming the variable ---------------------------

    @ParameterizedTest
    @ValueSource(strings = {
        "widgets",
        "acme/widgets/extra",
        "acme/",
        "/widgets",
        "https://github.com/acme",
        "acme/wid gets",
        "acme/../../etc",
    })
    void aMalformedRepoFailsFastAndNamesTheVariable(String malformed) {
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> BugReportConfig.fromMap(env(malformed, TOKEN)));

        assertTrue(failure.getMessage().contains(BugReportConfig.REPO),
                "an operator has to be told which variable to fix: " + failure.getMessage());
    }

    @Test
    void aNonHttpApiBaseUrlFailsFast() {
        Map<String, String> env = env("acme/widgets", TOKEN);
        env.put(BugReportConfig.API_BASE_URL, "file:///etc/passwd");

        IllegalStateException failure =
                assertThrows(IllegalStateException.class, () -> BugReportConfig.fromMap(env));
        assertTrue(failure.getMessage().contains(BugReportConfig.API_BASE_URL), failure.getMessage());
    }

    // -- the token is never in a printable form ------------------------------------------------

    @Test
    void toStringRedactsTheTokenBecauseConfigurationGetsLogged() {
        BugReportConfig config = BugReportConfig.fromMap(env("acme/widgets", TOKEN));

        String printed = config.toString();

        assertFalse(printed.contains(TOKEN),
                "a record's generated toString prints every component verbatim; this one must not: " + printed);
        assertTrue(printed.contains("<redacted>"),
                "the token must be visibly redacted, not omitted — otherwise 'redacted' reads as "
                        + "'not configured': " + printed);
        assertTrue(printed.contains("acme/widgets"), "the repository itself is not a secret: " + printed);
    }

    private static Map<String, String> env(String repo, String token) {
        Map<String, String> env = new HashMap<>();
        env.put(BugReportConfig.REPO, repo);
        env.put(BugReportConfig.TOKEN, token);
        return env;
    }
}
