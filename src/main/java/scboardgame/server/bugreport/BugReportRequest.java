package scboardgame.server.bugreport;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import scboardgame.server.codec.OutboundJson;

/**
 * A parsed, validated {@code POST /api/bug-report} body:
 *
 * <pre>
 * {"text": "...", "client": { ... }, "eventLog": ["line", ...]}
 * </pre>
 *
 * <p>{@code text} is required and non-blank; {@code client} and {@code eventLog} are optional.
 * {@code client} is free-form on purpose — a client should be able to add a field (app version,
 * screen size, feature flags) without a server release — so it is carried as an opaque {@link
 * JsonNode} and rendered, never interpreted.
 *
 * <h2>The size caps, and why these numbers</h2>
 *
 * <ul>
 *   <li><b>{@value #MAX_REQUEST_BYTES} bytes of request body</b> ({@value #MAX_REQUEST_KIB} KiB).
 *       Checked against {@code Content-Length} <em>before</em> the body is read, so an oversized
 *       report is rejected without ever being buffered. It comfortably holds a long report plus a
 *       few thousand log lines, and is small enough that an endpoint requiring no authentication
 *       cannot be used to make the server hold megabytes per connection.
 *   <li><b>{@value #MAX_TEXT_CHARS} characters of freetext.</b> Roughly fifteen hundred words —
 *       more than anyone types into a bug box, and a limit a UI can show as a counter. Over-long
 *       text is <b>rejected</b> rather than truncated: the user's own words are the one part of the
 *       report that must never be silently shortened, and unlike a log there is nobody but the user
 *       who can decide what to cut.
 *   <li><b>The event log is not capped by count here.</b> The byte cap already bounds it, and a
 *       report that gets rejected because the user's session happened to be long is a report that
 *       does not get filed. Whatever does not fit into the issue is dropped at assembly time
 *       instead — <em>with the drop announced in the issue</em> (see {@link IssueAssembler}).
 * </ul>
 */
public record BugReportRequest(String text, Optional<JsonNode> client, List<String> eventLog) {

    /** The request-body cap, in KiB — see the class note for the reasoning. */
    public static final int MAX_REQUEST_KIB = 128;

    /** The request-body cap in bytes; enforced against {@code Content-Length} before reading. */
    public static final int MAX_REQUEST_BYTES = MAX_REQUEST_KIB * 1024;

    /** The freetext cap, in characters. Over-long text is a 400, never a silent truncation. */
    public static final int MAX_TEXT_CHARS = 8_000;

    /**
     * Parses and validates a request body.
     *
     * @throws BadReportException on anything a client can fix: unparseable JSON, a non-object body,
     *         a missing/blank/non-string {@code text}, an over-long {@code text}, or an {@code
     *         eventLog} that is not an array of strings.
     */
    public static BugReportRequest parse(String body) {
        if (body == null || body.isBlank()) {
            throw new BadReportException("the request body is empty; expected {\"text\":\"...\"}");
        }
        JsonNode root;
        try {
            root = OutboundJson.mapper().readTree(body);
        } catch (JsonProcessingException e) {
            throw new BadReportException("the request body is not valid JSON: " + e.getOriginalMessage());
        }
        if (root == null || !root.isObject()) {
            throw new BadReportException("the request body must be a JSON object with a \"text\" field");
        }

        JsonNode textNode = root.get("text");
        if (textNode == null || textNode.isNull()) {
            throw new BadReportException("\"text\" is required — a bug report with no description is not one");
        }
        if (!textNode.isTextual()) {
            throw new BadReportException("\"text\" must be a string");
        }
        String raw = textNode.asText();
        if (raw.length() > MAX_TEXT_CHARS) {
            throw new BadReportException("\"text\" is " + raw.length() + " characters; the limit is "
                    + MAX_TEXT_CHARS + ". It is not truncated for you — your own words are the part of "
                    + "the report nobody else can shorten correctly. Please trim it and resubmit.");
        }
        String text = sanitize(raw);
        if (text.isBlank()) {
            throw new BadReportException("\"text\" is blank — describe what went wrong");
        }

        JsonNode clientNode = root.get("client");
        Optional<JsonNode> client = clientNode == null || clientNode.isNull()
                ? Optional.empty()
                : Optional.of(clientNode);

        return new BugReportRequest(text, client, parseEventLog(root.get("eventLog")));
    }

    private static List<String> parseEventLog(JsonNode node) {
        if (node == null || node.isNull()) {
            return List.of();
        }
        if (!node.isArray()) {
            throw new BadReportException("\"eventLog\" must be an array of strings");
        }
        List<String> lines = new ArrayList<>(node.size());
        for (JsonNode element : node) {
            if (!element.isTextual()) {
                throw new BadReportException(
                        "\"eventLog\" must be an array of strings; found a " + element.getNodeType()
                                + " element");
            }
            lines.add(sanitize(element.asText()));
        }
        return List.copyOf(lines);
    }

    /**
     * Normalizes line endings and drops control characters other than newline and tab.
     *
     * <p>This is presentation hygiene, not the security control — a stray {@code \r} or {@code \f}
     * in the middle of a Markdown document renders as garbage and can make a fenced block look
     * broken, which then reads as "the server mangled my report". The control that actually stops
     * the freetext from escaping its section is {@link IssueAssembler}'s fence sizing; this only
     * makes the result legible.
     */
    private static String sanitize(String raw) {
        StringBuilder out = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\r') {
                // CRLF -> LF; a lone CR also becomes a newline rather than vanishing.
                if (i + 1 < raw.length() && raw.charAt(i + 1) == '\n') {
                    continue;
                }
                out.append('\n');
            } else if (c == '\n' || c == '\t' || !Character.isISOControl(c)) {
                out.append(c);
            }
        }
        return out.toString();
    }
}
