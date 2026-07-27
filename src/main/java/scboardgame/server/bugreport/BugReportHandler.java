package scboardgame.server.bugreport;

import com.fasterxml.jackson.databind.node.ObjectNode;
import engine.state.PlayerId;
import io.javalin.http.Context;
import io.javalin.router.JavalinDefaultRoutingApi;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import scboardgame.server.codec.OutboundJson;
import scboardgame.server.host.GameHostRegistry;

/**
 * {@code GET /api/bug-report/config} and {@code POST /api/bug-report} — a player types what went
 * wrong, and the server files it as a GitHub issue with the whole game attached.
 *
 * <pre>
 * GET  /api/bug-report/config
 *   200 {"apiVersion":1,"enabled":true|false,"maxTextChars":8000,"maxRequestBytes":131072}
 *
 * POST /api/bug-report
 *   body {"text":"...", "client":{...}, "eventLog":["line", ...]}   // text required; rest optional
 *   201 {"apiVersion":1,"url":"https://github.com/&lt;owner&gt;/&lt;repo&gt;/issues/&lt;n&gt;","number":&lt;n&gt;}
 *   400 {"apiVersion":1,"error":"..."}   empty text, oversized body, malformed
 *   429 {"apiVersion":1,"error":"..."}   rate limited (Retry-After)
 *   502 {"apiVersion":1,"error":"..."}   GitHub rejected the issue or was unreachable
 *   503 {"apiVersion":1,"error":"bug reporting is not configured"}
 * </pre>
 *
 * <h2>Order of checks, and why it is that order</h2>
 *
 * Disabled first (no body is read at all for a feature that is off), then the size cap against
 * {@code Content-Length} (so an oversized report is refused before it is buffered), then the rate
 * limit (so a flood of <em>malformed</em> bodies is bounded too, not just a flood of valid ones),
 * then parsing, then the network call. Each step is cheaper than the one after it.
 *
 * <h2>Authentication</h2>
 *
 * None required — the same as {@code GET /api/status}/{@code /api/health}, and deliberately not
 * more. A bug report is most valuable exactly when something is broken enough that the client's
 * seat token is not working; demanding one would silence the reports worth having. A bearer token
 * <em>is</em> honored when present: it attributes the issue to a seat. An unresolvable token is not
 * an error here, it is simply an unattributed report. Abuse resistance comes from {@link
 * BugReportRequest#MAX_REQUEST_BYTES} and {@link RateLimit} instead.
 *
 * <h2>The token</h2>
 *
 * This class never reads {@link BugReportConfig.Destination#token()} except to redact with it: every
 * message that reaches a response body or a log line goes through {@link Redaction} first. That is
 * the second of two independent defenses — the first being that {@link IssueAssembler} is never
 * given the token at all — because "the upstream error text is safe" is the kind of invariant that
 * breaks quietly.
 */
public final class BugReportHandler {

    private static final Logger LOG = LoggerFactory.getLogger(BugReportHandler.class);

    /** The body of the 503. Fixed wording, so a client can branch on it without parsing prose. */
    static final String DISABLED_MESSAGE = "bug reporting is not configured";

    private final GameHostRegistry registry;
    private final BugReportConfig config;
    private final Optional<GitHubIssues> gitHub;
    private final RateLimit rateLimit;

    /**
     * The production wiring: a real {@link HttpGitHubIssues} when configured, and nothing at all
     * when not — a disabled server constructs no HTTP client and holds no credential.
     */
    public static BugReportHandler from(GameHostRegistry registry, BugReportConfig config) {
        return new BugReportHandler(registry, config,
                config.destination().map(HttpGitHubIssues::new), new RateLimit());
    }

    /**
     * As {@link #from}, with the GitHub client and the limiter supplied — the seam that lets tests
     * drive an in-process fake, or a real {@link HttpGitHubIssues} aimed at a local stub, so that
     * no test ever creates an issue in a real repository.
     */
    public BugReportHandler(GameHostRegistry registry, BugReportConfig config,
                            Optional<GitHubIssues> gitHub, RateLimit rateLimit) {
        this.registry = registry;
        this.config = config;
        this.gitHub = gitHub;
        this.rateLimit = rateLimit;
    }

    public void register(JavalinDefaultRoutingApi routes) {
        routes.get("/api/bug-report/config", this::describe);
        routes.post("/api/bug-report", this::submit);
    }

    /**
     * What the client needs to decide whether to show the tab and how to size its input — and
     * nothing else. No repository, no owner, no token: a client that could read where reports go
     * could also work out what account they go through.
     */
    private void describe(Context ctx) {
        ObjectNode body = envelope();
        body.put("enabled", config.enabled());
        body.put("maxTextChars", BugReportRequest.MAX_TEXT_CHARS);
        body.put("maxRequestBytes", BugReportRequest.MAX_REQUEST_BYTES);
        ctx.status(200).json(body);
    }

    private void submit(Context ctx) {
        if (!config.enabled() || gitHub.isEmpty()) {
            respond(ctx, 503, DISABLED_MESSAGE);
            return;
        }
        Optional<String> tooLarge = oversized(ctx);
        if (tooLarge.isPresent()) {
            respond(ctx, 400, tooLarge.get());
            return;
        }
        if (!rateLimit.tryAcquire(clientKey(ctx))) {
            ctx.header("Retry-After", String.valueOf(rateLimit.retryAfterSeconds()));
            respond(ctx, 429, "too many bug reports from this client; try again in at most "
                    + rateLimit.retryAfterSeconds() + " seconds");
            return;
        }

        BugReportRequest request;
        try {
            String body = ctx.body();
            if (body.getBytes(StandardCharsets.UTF_8).length > BugReportRequest.MAX_REQUEST_BYTES) {
                respond(ctx, 400, sizeMessage(BugReportRequest.MAX_REQUEST_BYTES + 1L));
                return;
            }
            request = BugReportRequest.parse(body);
        } catch (BadReportException e) {
            respond(ctx, 400, e.getMessage());
            return;
        }

        GameHostRegistry.Session session = registry.current();
        GitHubIssues.NewIssue issue = IssueAssembler.assemble(
                request, reporter(ctx, session), ReportContext.capture(session), Instant.now());

        GitHubIssues.CreatedIssue created;
        try {
            created = gitHub.get().create(issue);
        } catch (GitHubUnavailableException e) {
            // Redacted a second time on the way out. HttpGitHubIssues already did it on the way in;
            // this covers any future implementation of the seam that forgets to.
            String safe = redact(e.getMessage());
            LOG.warn("bug report could not be filed: {}", safe);
            respond(ctx, 502, safe);
            return;
        }

        LOG.info("bug report filed as issue #{} ({} journal entries attached)",
                created.number(), session.host().journal().size());
        ObjectNode body = envelope();
        body.put("url", created.url());
        body.put("number", created.number());
        ctx.status(201).json(body);
    }

    /**
     * Rejects an over-large report from its {@code Content-Length} alone, before {@code ctx.body()}
     * is ever called — the difference between refusing to buffer it and buffering it to find out
     * how big it was. A request that declares no length (chunked) falls through to the post-read
     * check in {@link #submit}, itself bounded by Javalin's own request-size ceiling.
     */
    private static Optional<String> oversized(Context ctx) {
        long declared = declaredLength(ctx);
        if (declared > BugReportRequest.MAX_REQUEST_BYTES) {
            return Optional.of(sizeMessage(declared));
        }
        return Optional.empty();
    }

    private static long declaredLength(Context ctx) {
        String header = ctx.header("Content-Length");
        if (header != null) {
            try {
                return Long.parseLong(header.trim());
            } catch (NumberFormatException e) {
                // Fall through to the container's own parse, which reports -1 for anything it
                // could not make sense of.
            }
        }
        return ctx.contentLength();
    }

    private static String sizeMessage(long declared) {
        return "the request body is " + declared + " bytes; the limit is "
                + BugReportRequest.MAX_REQUEST_BYTES + " (" + BugReportRequest.MAX_REQUEST_KIB
                + " KiB). Send fewer event-log lines — the server attaches its own journal anyway.";
    }

    /**
     * The rate-limit key: the peer address. Deliberately not any client-supplied header — an
     * {@code X-Forwarded-For} a caller can write is a rate limit a caller can opt out of. See
     * {@link RateLimit} on why the global cap is what actually holds when every caller shares one
     * address behind a proxy.
     */
    private static String clientKey(Context ctx) {
        String ip = ctx.ip();
        return ip == null || ip.isBlank() ? "unknown" : ip;
    }

    /**
     * How the reporter is described in the issue. A resolvable bearer token names the seat; anything
     * else is reported as unauthenticated rather than refused — see the class note on why this
     * endpoint does not require a token.
     */
    private static String reporter(Context ctx, GameHostRegistry.Session session) {
        String header = ctx.header("Authorization");
        if (header != null && header.startsWith("Bearer ")) {
            String token = header.substring("Bearer ".length()).trim();
            Optional<PlayerId> seat = token.isEmpty() ? Optional.empty() : session.seats().resolve(token);
            if (seat.isPresent()) {
                return "seat `" + seat.get().leader() + "` (bearer token)";
            }
        }
        return "an unauthenticated client (no usable seat token was presented)";
    }

    private String redact(String message) {
        return config.destination()
                .map(destination -> Redaction.redact(message, destination.token()))
                .orElse(message);
    }

    private static ObjectNode envelope() {
        ObjectNode body = OutboundJson.mapper().createObjectNode();
        body.put("apiVersion", OutboundJson.API_VERSION);
        return body;
    }

    private static void respond(Context ctx, int status, String error) {
        ObjectNode body = envelope();
        body.put("error", error);
        ctx.status(status).json(body);
    }
}
