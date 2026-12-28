package scboardgame.server.bugreport;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import scboardgame.server.codec.OutboundJson;

/**
 * Turns a {@link BugReportRequest} plus the server's own {@link ReportContext} into the {@code
 * (title, body)} pair {@link GitHubIssues} files.
 *
 * <p><b>It is never handed the GitHub token, and it has no way to obtain one.</b> That is the
 * primary reason the token cannot end up in an issue body: not a filter, but the absence of the
 * value. {@link HttpGitHubIssues} redacts what this class produces anyway, in case a user pasted
 * their own copy of the token into the freetext.
 *
 * <h2>Two hostile inputs, two different defenses</h2>
 *
 * The freetext and the client-supplied context/log are attacker-controlled text landing in a
 * Markdown document that a maintainer will read, next to server-assembled sections that must stay
 * trustworthy. Neither may break out of its section and forge, say, a "server event log" heading.
 *
 * <ul>
 *   <li><b>The freetext and the client context use a <em>sized</em> fence</b> — the opening and
 *       closing runs are one backtick longer than the longest run anywhere inside, so no content
 *       can close the block early. Both are individually capped ({@value
 *       BugReportRequest#MAX_TEXT_CHARS} and {@value #MAX_CLIENT_CONTEXT_CHARS} characters), which
 *       bounds how large that fence can get.
 *   <li><b>The two event logs use an indented code block</b> (four spaces per line) instead. An
 *       indented block has no delimiter at all, so there is nothing to close and no fence length to
 *       compute — which matters here specifically because the log sections are the ones whose size
 *       is budgeted to the character: a sized fence's overhead depends on the content (a client
 *       could send ten thousand consecutive backticks and blow a fixed budget), while indentation
 *       costs exactly four characters per line, known in advance.
 * </ul>
 *
 * <h2>Redacted and unredacted, never confusable</h2>
 *
 * The report carries two views of the same game and a reader must never mistake one for the other.
 * The client's event log is <b>the reporting player's redacted slice</b> — what that one seat could
 * see, which is exactly the picture the bug was reported from. {@link ReportContext#fullState()} and
 * {@link ReportContext#serverEventLog()} are <b>the server's full unredacted ground truth</b>, every
 * seat's hidden information included. Each section says which it is in its own heading and its own
 * lead sentence, and the body opens with a warning that the issue spoils an in-progress game,
 * because whoever chose the destination repository is the only one who can weigh that.
 *
 * <h2>Truncation is announced, always</h2>
 *
 * GitHub caps an issue body at {@value #MAX_ISSUE_BODY_CHARS} characters, and full unredacted state
 * is not small. When the assembled report exceeds the limit the bulk is trimmed in a fixed priority
 * order — <b>the user's own words are never touched</b> (they were rejected at {@value
 * BugReportRequest#MAX_TEXT_CHARS} characters rather than shortened), then the full state, then the
 * journal, then the client's log — and every trim is stated in the issue, in place, with exact
 * counts. A log that has quietly lost its first thousand entries but looks complete is worse than no
 * log: it makes a maintainer conclude the game started at the wrong point. Log entries are dropped
 * from the <em>front</em>, keeping the tail, because whatever the report is about happened last; the
 * state blob is clipped from the <em>end</em>, keeping the head, and is labelled as no longer valid
 * JSON so nobody tries to parse it.
 */
public final class IssueAssembler {

    /** GitHub's hard limit on an issue body. Exceeding it is a 422 from their API, not a truncation. */
    public static final int MAX_ISSUE_BODY_CHARS = 65_536;

    /** How much client-supplied context JSON is reproduced. Clipped (announced) past this. */
    static final int MAX_CLIENT_CONTEXT_CHARS = 4_000;

    /** How much of the freetext's first line becomes the issue title. */
    static final int MAX_TITLE_SUMMARY_CHARS = 72;

    /** Every issue this server files is titled this way, so they are findable and obviously automated. */
    static final String TITLE_PREFIX = "[bug report] ";

    /**
     * Headroom set aside inside each log section's budget for its truncation notice. Comfortably
     * larger than the longest notice {@link #truncationNotice} can produce, which is what makes the
     * budget arithmetic an upper bound rather than an estimate.
     */
    private static final int ANNOUNCEMENT_RESERVE = 512;

    /** Slack between the computed body length and the hard limit. Pure paranoia; costs nothing. */
    private static final int SAFETY_MARGIN = 64;

    /**
     * The full unredacted state's first claim on the space the three bulky sections share, as a
     * percentage.
     *
     * <p>The state outranks the journal, which outranks the client's log — that is the stated
     * priority. It is expressed as a first claim rather than as "take everything you need" for one
     * reason: a mid-game {@code GameState} can be larger than the whole limit on its own, and a
     * strict reading would then leave a maintainer a clipped snapshot and <em>no</em> record of how
     * the game got there. 70% keeps the state clearly dominant while guaranteeing the journal
     * something to work with. Whatever the state does not use flows straight down the order.
     */
    private static final int STATE_FIRST_CLAIM_PERCENT = 70;

    /**
     * A floor, not a share: the client's log is last in priority, but a <em>short</em> one — the
     * usual case, a few dozen lines the user actually saw — should never be crowded out entirely by
     * a long journal. Reserved out of what is left after the state, and released back to the journal
     * whenever the client's log is smaller than this.
     */
    private static final int CLIENT_LOG_FLOOR_PERCENT = 10;

    private static final String CODE_INDENT = "    ";

    private IssueAssembler() {
    }

    /**
     * Assembles the issue.
     *
     * @param reporter how the reporter is described in the issue — a seat name when the request
     *                 carried a resolvable bearer token, otherwise a plain "unauthenticated"
     *                 marker. Never a token.
     * @param filedAt  passed in rather than read from the clock so the assembled body is a pure
     *                 function of its inputs and the truncation tests are deterministic.
     */
    public static GitHubIssues.NewIssue assemble(BugReportRequest request, String reporter,
                                                 ReportContext context, Instant filedAt) {
        String header = spoilerWarning()
                + header(reporter, context, filedAt, true)
                + reportedTextSection(request)
                + clientContextSection(request);

        List<String> clientLog = indent(request.eventLog());
        List<String> serverLog = indent(context.serverEventLog());

        // Measure the body with all three bulky sections absent; whatever is left under the limit is
        // what they share. Because render() is pure concatenation, the final length is exactly this
        // measurement plus the three blocks' lengths — no estimating.
        int fixed = render(header, "", "", "").length();
        int budget = MAX_ISSUE_BODY_CHARS - fixed - SAFETY_MARGIN;

        // Priority order, top down: full state, then the journal, then the client's log.
        String stateBlock = stateBlock(context.fullState(),
                Math.max(0, budget * STATE_FIRST_CLAIM_PERCENT / 100));
        int afterState = Math.max(0, budget - stateBlock.length());
        int clientFloor = Math.max(0, afterState * CLIENT_LOG_FLOOR_PERCENT / 100);

        String serverBlock = logBlock(serverLog, Math.max(0, afterState - clientFloor),
                "journal entries",
                "_The journal is empty — no command has been committed in this game yet._");
        String clientBlock = logBlock(clientLog, Math.max(0, afterState - serverBlock.length()),
                "client log lines", "_The client sent no event log._");

        String body = render(header, clientBlock, stateBlock, serverBlock);
        return new GitHubIssues.NewIssue(title(request.text()), clip(body));
    }

    /**
     * As {@link #assemble}, for an issue that the players can read while they are still playing: no
     * state, no logs and no seed. The game id and the event number say where to look the rest up.
     */
    public static GitHubIssues.NewIssue assembleWithoutHidden(BugReportRequest request, String reporter,
                                                              ReportContext context, Instant filedAt) {
        String body = "> The game was still on when this was reported and anybody can read this issue, so the "
                + "state, the logs and the seed are left out. The game is stored under its id.\n\n"
                + header(reporter, context, filedAt, false)
                + reportedTextSection(request)
                + clientContextSection(request);
        return new GitHubIssues.NewIssue(title(request.text()), clip(body));
    }

    // -- title ---------------------------------------------------------------------------------

    /**
     * A short, scannable summary drawn from the report's first line — never the whole freetext,
     * which belongs in the body where it can be read with its formatting intact.
     *
     * <p>Collapsed to a single line and stripped of control characters, because a GitHub title is
     * plain text and an embedded newline produces a title that silently ends early.
     */
    static String title(String text) {
        String firstLine = text.strip().lines().findFirst().orElse("");
        String summary = firstLine.replaceAll("\\p{Cntrl}", " ").replaceAll("\\s+", " ").strip();
        if (summary.isEmpty()) {
            summary = "(no summary line)";
        }
        if (summary.length() > MAX_TITLE_SUMMARY_CHARS) {
            summary = summary.substring(0, MAX_TITLE_SUMMARY_CHARS - 1).strip() + "…";
        }
        return TITLE_PREFIX + summary;
    }

    // -- body ----------------------------------------------------------------------------------

    private static String render(String header, String clientLogBlock, String stateBlock,
                                 String serverLogBlock) {
        return header
                + "\n## Client event log — the reporting player's REDACTED view\n\n"
                + "What that one seat could see, as the client reported it. **Client-supplied, "
                + "untrusted, and redacted by construction** — it is here because it is the picture "
                + "the report was written from, not because it is ground truth. Do not read a gap "
                + "here as missing state; read it as hidden state. The authoritative version is "
                + "below.\n\n"
                + clientLogBlock
                + "\n## Server state — FULL and UNREDACTED\n\n"
                + "The complete authoritative `GameState` as JSON: every player's hidden "
                + "information, the `Rng`, the undrawn decks. Taken from the server's raw state "
                + "snapshot, never through `Engine.viewFor`, so nothing here is filtered for any "
                + "seat.\n\n"
                + stateBlock
                + "\n## Server event log — FULL and UNREDACTED (authoritative)\n\n"
                + "The server's own journal: every committed command in `seq` order with the raw "
                + "`Event`s it produced — not the `RedactedEvent`s the live feed carries. Together "
                + "with the seed record above (seats, ruleset, RNG seed) this replays the game "
                + "exactly.\n\n"
                + serverLogBlock;
    }

    /**
     * Stated once, at the very top, where a human filing or triaging cannot miss it. Not a gate —
     * whoever set {@code SC_BUGREPORT_GITHUB_REPO} chose where these land and is the only party who
     * can weigh it — but "this issue tells you your opponent's hand" is not something anyone should
     * discover by reading far enough.
     */
    private static String spoilerWarning() {
        return "> **This issue contains the server's FULL, UNREDACTED game state.** Anyone who can "
                + "read it can see every player's hidden information — hands, decks and the RNG. "
                + "That is deliberate: a report limited to the reporter's own redacted view usually "
                + "cannot diagnose the bug it is about. Be aware of it before filing these into a "
                + "tracker the players themselves can read while a game is still in progress.\n\n";
    }

    private static String header(String reporter, ReportContext c, Instant filedAt, boolean withSeed) {
        return "Filed automatically by the sc-boardgame server (`POST /api/bug-report`).\n\n"
                + "| | |\n|---|---|\n"
                + row("game id", code(c.gameId()))
                + row("reported by", reporter)
                + row("filed at", code(filedAt.toString()))
                + row("round / phase", c.round() + " / " + code(c.phase()))
                + row("current player", c.currentPlayer())
                + row("seats", String.join(", ", c.seats().stream().map(IssueAssembler::code).toList()))
                + row("ruleset", code(c.ruleset()))
                + (withSeed ? row("RNG seed", code(String.valueOf(c.rngSeed()))) : "")
                + row("journal watermark (seq)", code(String.valueOf(c.watermark())))
                + row("journal entries", String.valueOf(c.journalEntries()))
                + row("catalog schemaVersion", code(String.valueOf(c.catalogSchemaVersion())))
                + row("engine build", code(c.engineVersion()))
                + row("server build", code(c.serverVersion()))
                + "\n";
    }

    private static String reportedTextSection(BugReportRequest request) {
        return "\n## Reported text\n\n"
                + "Verbatim, exactly as the user typed it. **Untrusted input** — everything outside "
                + "this block was assembled by the server.\n\n"
                + fenced(request.text(), "text")
                + "\n";
    }

    private static String clientContextSection(BugReportRequest request) {
        StringBuilder section = new StringBuilder("\n## Client context\n\n");
        if (request.client().isEmpty()) {
            return section.append("_The client sent no context._\n").toString();
        }
        section.append("Client-supplied and untrusted; reproduced, not interpreted.\n\n");
        String json = pretty(request.client().get());
        if (json.length() > MAX_CLIENT_CONTEXT_CHARS) {
            section.append("**TRUNCATED** — the client sent ").append(json.length())
                    .append(" characters of context; only the first ").append(MAX_CLIENT_CONTEXT_CHARS)
                    .append(" are shown, so what follows is **not valid JSON**.\n\n");
            json = json.substring(0, MAX_CLIENT_CONTEXT_CHARS);
        }
        return section.append(fenced(json, "json")).append("\n").toString();
    }

    private static String pretty(JsonNode client) {
        try {
            return OutboundJson.mapper().writerWithDefaultPrettyPrinter().writeValueAsString(client);
        } catch (JsonProcessingException e) {
            // A JsonNode that Jackson cannot re-serialize should not exist; a bug report is
            // nonetheless the wrong place to turn a formatting problem into a failed submission.
            return client.toString();
        }
    }

    private static String row(String label, String value) {
        return "| **" + label + "** | " + value + " |\n";
    }

    /** Inline code, with any backtick in the value neutralized so it cannot end the span early. */
    private static String code(String value) {
        return "`" + value.replace("`", "'") + "`";
    }

    // -- untrusted-content fencing -------------------------------------------------------------

    /**
     * A fenced block whose delimiter is one backtick longer than the longest run inside it — the
     * CommonMark rule that makes arbitrary content unable to close the block early. A trailing
     * newline is normalized in so the closing fence always starts its own line.
     */
    static String fenced(String content, String language) {
        int ticks = Math.max(3, longestBacktickRun(content) + 1);
        String fence = "`".repeat(ticks);
        String normalized = content.endsWith("\n") ? content : content + "\n";
        return fence + language + "\n" + normalized + fence + "\n";
    }

    private static int longestBacktickRun(String content) {
        int longest = 0;
        int run = 0;
        for (int i = 0; i < content.length(); i++) {
            if (content.charAt(i) == '`') {
                run++;
                longest = Math.max(longest, run);
            } else {
                run = 0;
            }
        }
        return longest;
    }

    // -- log blocks and truncation -------------------------------------------------------------

    /**
     * The full-state block: one fenced JSON blob, clipped from the end if it does not fit and
     * labelled as clipped.
     *
     * <p>Clipped from the <em>end</em>, unlike the logs: a {@code GameState} JSON document is a tree
     * whose head carries the flow, the ruleset and the seat roster, so the first N characters are
     * the readable, orienting part. Half a document is of course not parseable, which is why the
     * notice says so outright and gives the exact character count that went missing — a clipped blob
     * that still looks like JSON invites someone to paste it into a tool and conclude the state is
     * corrupt.
     *
     * <p>The fence width is computed once from the whole blob before any budgeting, so the block's
     * final length is known exactly rather than estimated — the same discipline the indented log
     * blocks get for free.
     */
    private static String stateBlock(String json, int budget) {
        int ticks = Math.max(3, longestBacktickRun(json) + 1);
        int fenceOverhead = 2 * ticks + "json".length() + 3;
        int available = budget - ANNOUNCEMENT_RESERVE - fenceOverhead;
        if (available <= 0) {
            return "**TRUNCATED — the full server state (" + json.length() + " characters) did not "
                    + "fit in this issue at all.** GitHub's " + MAX_ISSUE_BODY_CHARS
                    + "-character body limit was already spent by the sections above.\n";
        }
        if (json.length() <= available) {
            return fenced(json, "json");
        }
        return "**TRUNCATED — " + (json.length() - available) + " of " + json.length()
                + " characters of server state were dropped.** It did not fit inside GitHub's "
                + MAX_ISSUE_BODY_CHARS + "-character issue-body limit, so this blob is clipped at "
                + "the end and is **no longer valid JSON** — do not try to parse it.\n\n"
                + fenced(json.substring(0, available), "json");
    }

    /**
     * Pre-indents each entry into a self-contained, newline-terminated chunk of an indented code
     * block. Doing it up front is what makes the budgeting exact: an entry's cost in the final
     * document is exactly the length of its indented form, so selecting a tail that fits is a
     * single backwards pass with no re-rendering.
     */
    private static List<String> indent(List<String> entries) {
        List<String> indented = new ArrayList<>(entries.size());
        for (String entry : entries) {
            StringBuilder chunk = new StringBuilder();
            for (String line : entry.split("\n", -1)) {
                chunk.append(CODE_INDENT).append(line).append('\n');
            }
            indented.add(chunk.toString());
        }
        return indented;
    }

    /**
     * The largest tail of {@code indented} that fits in {@code budget}, preceded by an explicit
     * notice whenever anything was dropped.
     */
    private static String logBlock(List<String> indented, int budget, String unit, String emptyNote) {
        if (indented.isEmpty()) {
            return emptyNote + "\n";
        }
        int available = budget - ANNOUNCEMENT_RESERVE;
        int kept = 0;
        int used = 0;
        for (int i = indented.size() - 1; i >= 0 && available > 0; i--) {
            int cost = indented.get(i).length();
            if (used + cost > available) {
                break;
            }
            used += cost;
            kept++;
        }
        if (kept == indented.size()) {
            return String.join("", indented) + "\n";
        }
        String notice = truncationNotice(indented.size(), kept, unit);
        if (kept == 0) {
            return notice + "\n";
        }
        return notice + "\n" + String.join("", indented.subList(indented.size() - kept, indented.size())) + "\n";
    }

    /**
     * The standing rule this project holds to: never truncate silently. A clipped log that looks
     * whole sends a maintainer chasing a game that appears to have started in the middle.
     */
    private static String truncationNotice(int total, int kept, String unit) {
        return "**TRUNCATED — " + (total - kept) + " of " + total + " " + unit + " were dropped.**\n"
                + "The assembled report exceeded GitHub's " + MAX_ISSUE_BODY_CHARS
                + "-character issue-body limit"
                + (kept == 0
                        ? ", and this section did not fit at all.\n"
                        : ", so only the " + kept + " most recent are shown below. The oldest were dropped "
                                + "first, because what a report is about happened last.\n");
    }

    /**
     * The last line of defense. The budgeting above already keeps the body under the limit; this
     * catches the case it cannot — a fixed header that on its own exceeds it — and, true to the
     * same rule, says so in the text rather than handing GitHub a body that just stops.
     */
    private static String clip(String body) {
        if (body.length() <= MAX_ISSUE_BODY_CHARS) {
            return body;
        }
        String marker = "\n\n**TRUNCATED — this report was clipped at GitHub's "
                + MAX_ISSUE_BODY_CHARS + "-character issue-body limit. Everything after this point "
                + "is missing.**\n";
        return body.substring(0, MAX_ISSUE_BODY_CHARS - marker.length()) + marker;
    }
}
