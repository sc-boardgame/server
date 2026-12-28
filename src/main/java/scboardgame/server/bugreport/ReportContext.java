package scboardgame.server.bugreport;

import com.fasterxml.jackson.databind.node.ObjectNode;
import engine.command.Command;
import engine.event.Event;
import engine.state.GameState;
import engine.state.PlayerId;
import java.util.ArrayList;
import java.util.List;
import scboardgame.server.auth.CommandActor;
import scboardgame.server.codec.CatalogJson;
import scboardgame.server.codec.CommandCodec;
import scboardgame.server.codec.OutboundJson;
import scboardgame.server.host.GameHost;
import scboardgame.server.host.GameHostRegistry;
import scboardgame.server.host.GameStatus;
import scboardgame.server.host.Journal;
import scboardgame.server.persistence.BuildInfo;

/**
 * Everything the <em>server</em> knows about the game a bug report is about, flattened into plain
 * strings and captured at the moment the report arrives.
 *
 * <h2>Why the server assembles this rather than trusting the client's copy</h2>
 *
 * A bug report exists because the client's model of the game and the server's disagree; asking the
 * client what happened would therefore reproduce exactly the wrong half of the picture. The
 * journal is the server's re-foldable truth ({@code Journal}'s own contract): the seed record plus
 * the command log replays the game <em>exactly</em>, Setup shuffles included. That combination —
 * {@link #seats()} + {@link #ruleset()} + {@link #rngSeed()} + {@link #serverEventLog()} — is the
 * single most valuable thing an issue can carry, because it turns "it broke somehow" into a
 * deterministic replay.
 *
 * <p>The client's own log is still worth having, and {@link IssueAssembler} includes it — clearly
 * labelled as the client's view, since it is what the user was actually looking at when they hit
 * submit. It is context, not evidence.
 *
 * <h2>Unredacted, deliberately — this is the whole point</h2>
 *
 * {@link #fullState()} is {@code GameHost.currentState()} serialized whole: <b>every</b> player's
 * hand, the {@code Rng}, the undrawn decks, the lot. {@link #serverEventLog()} carries each raw
 * {@code Event} in full, not a {@code RedactedEvent}. Neither goes anywhere near {@code
 * EventRedactor} or {@code Engine.viewFor}.
 *
 * <p>That is a considered inversion of this codebase's usual discipline, not an oversight. Every
 * other outbound path redacts by construction because it is answering <em>a seat</em>
 * (architecture.md's redaction boundary), and a seat may not see another seat's cards. A bug report
 * is not answering a seat: it is answering a maintainer, and the class of bug worth reporting —
 * "the board shows something impossible", "my opponent's move did not do what it should" — is
 * frequently invisible from inside the reporter's own redacted slice. Handing a maintainer that
 * slice would reproduce precisely the half of the picture that is already known to be wrong.
 *
 * <p>The cost is real and is stated where a human will see it: the assembled issue opens with a
 * warning that it carries full unredacted state and would spoil an in-progress game for anyone who
 * reads it. Filing into a tracker the players themselves can read is a deployment decision, made by
 * whoever sets {@code SC_BUGREPORT_GITHUB_REPO}.
 *
 * <p>The client's own log stays in the report too, and {@link IssueAssembler} labels it explicitly
 * as the <em>reporting player's redacted view</em> — the two must never be confusable, because a
 * reader who mistakes a redacted slice for ground truth will conclude the state is corrupt when it
 * is merely hidden.
 */
public record ReportContext(
        String gameId,
        List<String> seats,
        String ruleset,
        long rngSeed,
        int round,
        String phase,
        String currentPlayer,
        long watermark,
        int journalEntries,
        String fullState,
        List<String> serverEventLog,
        int catalogSchemaVersion,
        String engineVersion,
        String serverVersion) {

    /** Rendered when {@code GameStatus.currentPlayer()} is legitimately absent (see {@code GameStatus}). */
    private static final String NO_CURRENT_PLAYER = "(none — no single seat is on the clock)";

    /** Captures the live game's state and journal. Lock-free: only {@code GameHost}'s public reads. */
    public static ReportContext capture(GameHostRegistry.Session session) {
        return capture(session, BuildInfo.load());
    }

    /** As {@link #capture(GameHostRegistry.Session)}, with an explicit {@link BuildInfo} (test seam). */
    public static ReportContext capture(GameHostRegistry.Session session, BuildInfo buildInfo) {
        GameHost host = session.host();
        GameStatus status = host.status();
        Journal journal = host.journal();
        Journal.Seed seed = journal.seed();

        return new ReportContext(
                session.gameId(),
                session.players().stream().map(PlayerId::leader).toList(),
                OutboundJson.encode(session.ruleset()).toString(),
                seed.seed(),
                status.round(),
                status.phase().name(),
                status.currentPlayer().map(PlayerId::leader).orElse(NO_CURRENT_PLAYER),
                host.watermark(),
                journal.size(),
                renderFullState(host),
                renderJournal(journal),
                CatalogJson.SCHEMA_VERSION,
                buildInfo.engineVersion(),
                buildInfo.serverVersion());
    }

    /**
     * The whole authoritative {@code GameState} as JSON — <b>unredacted</b>.
     *
     * <p>{@code GameHost.currentState()} is the raw snapshot, the accessor whose own Javadoc says it
     * is "not part of the redaction boundary"; {@code viewFor}/{@code viewWithWatermark} are the
     * redacting ones and are deliberately not used here. {@code OutboundJson.encode} then walks it
     * generically — every record component, every {@code PMap}, the {@code Rng} included — so what
     * lands in the issue is ground truth for every seat, not the reporter's slice of it.
     *
     * <p><b>A state that will not serialize must not stop a report from being filed.</b>
     * {@code OutboundJson} throws by design when it meets a shape it does not know: that is its
     * drift alarm, and it is exactly right on a response path. Here it would mean the one report
     * describing a novel engine shape is the one report that cannot be sent. The failure is
     * therefore recorded <em>in the issue</em>, in place of the state and named as such, which is
     * strictly more diagnostic than a 500 the reporter sees instead.
     */
    private static String renderFullState(GameHost host) {
        GameState state = host.currentState();
        try {
            // The earlier positions kept for undoing are whole states, and the command log leads to them anyway.
            return ((ObjectNode) OutboundJson.encode(state)).without("undoPoints").toString();
        } catch (RuntimeException e) {
            return "<the server could not serialize its own GameState: "
                    + e.getClass().getSimpleName() + ": " + e.getMessage()
                    + " — this is itself a drift signal worth investigating, and is reported here "
                    + "rather than turned into a failed submission>";
        }
    }

    /**
     * One entry per committed command, in {@code seq} order, with the command's full wire JSON and
     * every {@code Event} it produced <b>unredacted</b>:
     *
     * <pre>
     * [12] PlaceOrder  player1
     *      command: {"@type":"PlaceOrder","player":"player1",...}
     *      seq 12: {"@kind":"OrderPlaced","owner":"player1",...}
     *      seq 13: {"@kind":"TimeAdvanced",...}
     * </pre>
     *
     * <p>The events are the raw {@code engine.event.Event}s off the journal, not the {@code
     * RedactedEvent}s the SSE feed carries — a redacted journal would show the reporter exactly what
     * they already saw and could not have been wrong about. Each event is stamped with its own
     * global {@code seq} (the batch occupies the contiguous run from {@code firstSeq}), so a line
     * here lines up with an {@code id:} the client reported seeing.
     *
     * <p>Each entry is a single element of the returned list (embedded newlines and all) so {@link
     * IssueAssembler}'s truncation drops <em>whole entries</em> from the front rather than clipping
     * one in half — a half-written command line in a log is worse than an absent one, because it
     * looks like the command was malformed.
     */
    private static List<String> renderJournal(Journal journal) {
        List<String> entries = new ArrayList<>();
        for (Journal.Entry entry : journal.entriesFrom(0)) {
            Command command = entry.command();
            StringBuilder rendered = new StringBuilder()
                    .append('[').append(entry.firstSeq()).append("] ")
                    .append(command.getClass().getSimpleName()).append("  ").append(actorOf(command))
                    .append("\n     command: ").append(CommandCodec.encode(command));
            long seq = entry.firstSeq();
            for (Event event : entry.events()) {
                rendered.append("\n     seq ").append(seq++).append(": ").append(encodeEvent(event));
            }
            if (entry.events().isEmpty()) {
                rendered.append("\n     (no events)");
            }
            entries.add(rendered.toString());
        }
        return List.copyOf(entries);
    }

    /** Same "a drift alarm must not swallow the report" reasoning as {@link #renderFullState}. */
    private static String encodeEvent(Event event) {
        try {
            return OutboundJson.encode(event).toString();
        } catch (RuntimeException e) {
            return "<" + event.getClass().getSimpleName() + " could not be serialized: "
                    + e.getClass().getSimpleName() + ">";
        }
    }

    /**
     * Never lets a bug report fail because of the very invariant the reporter may be reporting.
     * {@code CommandActor.actorOf} throws on a {@code Command} variant with no {@code player}
     * component; that is a fine, loud failure on the command path, and a terrible one here — it
     * would turn "file a report about the broken thing" into "the report endpoint is broken too".
     */
    private static String actorOf(Command command) {
        try {
            return CommandActor.actorOf(command).leader();
        } catch (RuntimeException e) {
            return "<unknown actor>";
        }
    }

}
