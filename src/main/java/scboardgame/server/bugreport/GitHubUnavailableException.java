package scboardgame.server.bugreport;

/**
 * GitHub rejected the issue or could not be reached — mapped to HTTP <b>502</b> by {@link
 * BugReportHandler}, because the failure is squarely upstream of this server: the request was
 * well-formed and the feature is configured, but the thing this server depends on did not play
 * along.
 *
 * <p><b>The message is part of the security surface.</b> It is put verbatim into a client-visible
 * response body, so whatever constructs one must already have scrubbed the token and must never
 * include raw request headers. {@link HttpGitHubIssues} runs every message through {@link
 * Redaction} on the way in, and {@link BugReportHandler} runs it through again on the way out —
 * belt and braces, because "the message is safe" is an invariant nobody notices breaking.
 */
public final class GitHubUnavailableException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public GitHubUnavailableException(String message) {
        super(message);
    }

    /**
     * @param cause kept for a stack trace in the server's own logs; it is never rendered into the
     *              response, since a cause chain is exactly where an unredacted header string
     *              would hide.
     */
    public GitHubUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
