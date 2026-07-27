package scboardgame.server.bugreport;

/**
 * The one place a secret is scrubbed out of a string. Small enough to inline everywhere and
 * therefore exactly the kind of thing that gets inlined <em>almost</em> everywhere — so it lives
 * here, is applied at every boundary the token could conceivably cross (an exception message, a log
 * line, an HTTP response body, the issue body itself), and is asserted by its own test.
 *
 * <p>This is defense in depth, not the primary control. The primary control is that {@link
 * IssueAssembler} is never handed the token at all and {@link BugReportHandler} never reads it: a
 * string that never holds the secret cannot leak it. This class covers the one direction that
 * <em>isn't</em> under the server's control — text that came back from GitHub, or from a network
 * stack, which could echo a request header into an error message.
 */
final class Redaction {

    /** What a scrubbed secret is replaced by. Fixed and obvious, so nobody reads it as "empty". */
    static final String MARKER = "<redacted>";

    private Redaction() {
    }

    /**
     * Every occurrence of {@code secret} in {@code text}, replaced by {@link #MARKER}.
     *
     * <p>Short secrets are <b>not</b> treated as a special case that skips redaction: a short token
     * is a bad token, not a reason to print it. A {@code null}/blank secret is a no-op because
     * replacing the empty string would otherwise splice the marker between every character.
     */
    static String redact(String text, String secret) {
        if (text == null) {
            return null;
        }
        if (secret == null || secret.isEmpty()) {
            return text;
        }
        return text.replace(secret, MARKER);
    }
}
