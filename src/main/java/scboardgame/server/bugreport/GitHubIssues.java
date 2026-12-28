package scboardgame.server.bugreport;

/**
 * The seam between "assemble a bug report" and "actually create an issue on github.com".
 *
 * <p>It exists so the endpoint can be tested end-to-end without ever POSTing to a real repository.
 * Creating noise issues in somebody's tracker to prove a handler works is not a test, it is a
 * mistake with a URL attached — so every test drives either an in-process fake or {@link
 * HttpGitHubIssues} pointed at a local stub via {@link BugReportConfig#API_BASE_URL}.
 *
 * <p>Deliberately tiny: one method, one request shape, one result shape. Everything about GitHub's
 * REST API — the URL, the headers, the token, the JSON field names — lives behind it in {@link
 * HttpGitHubIssues}, so nothing else in the server has any notion of a GitHub credential.
 */
public interface GitHubIssues {

    /** What to file. Both fields are already fully assembled and size-capped by {@link IssueAssembler}. */
    record NewIssue(String title, String body) {
    }

    /** What GitHub said it created: the human-facing URL and the per-repository issue number. */
    record CreatedIssue(String url, long number) {
    }

    /**
     * Creates {@code issue}, returning the resulting issue's URL and number.
     *
     * @throws GitHubUnavailableException if GitHub refused the request or could not be reached.
     *         The message is safe to hand to a client: it never carries the token, a raw header, or
     *         a stack trace.
     */
    CreatedIssue create(NewIssue issue);

    /** Whether only the repository's members can read the issues. False if GitHub does not say so. */
    boolean isPrivate();
}
