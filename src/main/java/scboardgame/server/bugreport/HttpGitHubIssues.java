package scboardgame.server.bugreport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import scboardgame.server.codec.OutboundJson;

/**
 * The real {@link GitHubIssues}: one {@code POST /repos/{owner}/{repo}/issues} against whatever
 * {@link BugReportConfig.Destination#apiBaseUrl()} names. Uses the JDK's own {@code
 * java.net.http.HttpClient} — the server already ships no HTTP client library and does not need one
 * for a single request shape.
 *
 * <h2>The token</h2>
 *
 * This class is the <b>only</b> code in the server that reads {@link
 * BugReportConfig.Destination#token()}, and the only place it is written anywhere: into the {@code
 * Authorization} header of the outbound request. Three rules keep it there:
 *
 * <ul>
 *   <li><b>Nothing this class throws contains it.</b> Every message goes through {@link
 *       Redaction#redact} before it reaches a {@link GitHubUnavailableException} — including the
 *       upstream response snippet, which is the one string this server did not author and therefore
 *       the one that could conceivably echo a request header back.
 *   <li><b>Nothing this class sends contains it, other than the header.</b> The assembled title and
 *       body are redacted on the way out too. {@link IssueAssembler} never sees the token, so this
 *       can only ever fire if a <em>user</em> pasted their own copy of it into the freetext — at
 *       which point publishing it into an issue would be this server's fault, not theirs.
 *   <li><b>The response body is never returned raw.</b> Only a bounded, redacted snippet reaches
 *       an error message; a full body could be arbitrarily large and is not a client's business.
 * </ul>
 */
public final class HttpGitHubIssues implements GitHubIssues {

    /**
     * Long enough for a TLS handshake to a healthy api.github.com from a container in a cold pod,
     * short enough that a black-holed route fails the request instead of pinning a Jetty thread.
     */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);

    /**
     * The whole request. GitHub's issue-creation call is a small write that normally answers in
     * well under a second; 10 s is generous for a bad day and still bounded — a human waiting on a
     * "submit" button has an answer either way inside a reasonable pause.
     */
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);

    /**
     * How much of an upstream error body is quoted back. Enough to carry GitHub's own {@code
     * "message"} (which is what actually diagnoses a bad token, an archived repo, or issues being
     * disabled), far short of anything that could be used to push arbitrary content through this
     * server into a client.
     */
    private static final int ERROR_SNIPPET_CHARS = 400;

    /** GitHub pins REST behavior to a dated version; unset means "whatever is current", which drifts. */
    private static final String API_VERSION = "2022-11-28";

    private final BugReportConfig.Destination destination;
    private final HttpClient client;

    public HttpGitHubIssues(BugReportConfig.Destination destination) {
        this(destination, HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build());
    }

    /** As the public constructor, with an explicit client — a seam for tests that need a stubbed one. */
    HttpGitHubIssues(BugReportConfig.Destination destination, HttpClient client) {
        this.destination = destination;
        this.client = client;
    }

    @Override
    public CreatedIssue create(NewIssue issue) {
        String token = destination.token();
        ObjectNode payload = OutboundJson.mapper().createObjectNode();
        payload.put("title", Redaction.redact(issue.title(), token));
        payload.put("body", Redaction.redact(issue.body(), token));

        HttpRequest request = request(destination.issuesUri())
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(payload.toString(), StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            // The exception's own toString can name the host and the failure, never the header —
            // but it is still upstream-authored text, so it is redacted like everything else.
            throw unavailable("could not reach GitHub for " + destination.slug() + ": "
                    + summarize(e), token, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable("interrupted while filing the issue on " + destination.slug(), token, e);
        }

        if (response.statusCode() / 100 != 2) {
            throw unavailable("GitHub refused to create the issue on " + destination.slug()
                    + " (HTTP " + response.statusCode() + "): " + snippet(response.body()), token, null);
        }
        return parse(response.body(), token);
    }

    @Override
    public boolean isPrivate() {
        try {
            HttpResponse<String> response = client.send(request(destination.repositoryUri()).GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return response.statusCode() == 200
                    && OutboundJson.mapper().readTree(response.body()).path("private").asBoolean(false);
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private HttpRequest.Builder request(URI uri) {
        return HttpRequest.newBuilder(uri)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", API_VERSION)
                .header("Authorization", "Bearer " + destination.token())
                .timeout(REQUEST_TIMEOUT);
    }

    /**
     * GitHub answers 201 with the created issue. {@code html_url} is the canonical browser link
     * ({@code https://github.com/<owner>/<repo>/issues/<n>}) and is preferred over anything this
     * server could reconstruct — if GitHub renamed or transferred the repository, its answer is
     * right and a locally-built URL would be a 404 handed to a user as a success.
     */
    private CreatedIssue parse(String body, String token) {
        JsonNode json;
        try {
            json = OutboundJson.mapper().readTree(body);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw unavailable("GitHub accepted the issue for " + destination.slug()
                    + " but its response was not JSON: " + snippet(body), token, e);
        }
        JsonNode number = json.get("number");
        if (number == null || !number.isIntegralNumber()) {
            throw unavailable("GitHub accepted the issue for " + destination.slug()
                    + " but its response carried no issue number: " + snippet(body), token, null);
        }
        JsonNode url = json.get("html_url");
        String issueUrl = url != null && url.isTextual() && !url.asText().isBlank()
                ? url.asText()
                : "https://github.com/" + destination.slug() + "/issues/" + number.asLong();
        return new CreatedIssue(issueUrl, number.asLong());
    }

    private static GitHubUnavailableException unavailable(String message, String token, Throwable cause) {
        String safe = Redaction.redact(message, token);
        return cause == null
                ? new GitHubUnavailableException(safe)
                : new GitHubUnavailableException(safe, cause);
    }

    /** Class name + message, never a stack trace — a stack is for the server's log, not a response. */
    private static String summarize(Throwable e) {
        String message = e.getMessage();
        return e.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }

    /** A bounded, whitespace-collapsed quote of an upstream body. Redaction happens in {@link #unavailable}. */
    private static String snippet(String body) {
        if (body == null || body.isBlank()) {
            return "<empty response body>";
        }
        String collapsed = body.strip().replaceAll("\\s+", " ");
        return collapsed.length() <= ERROR_SNIPPET_CHARS
                ? collapsed
                : collapsed.substring(0, ERROR_SNIPPET_CHARS) + "… (truncated)";
    }
}
