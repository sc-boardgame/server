package scboardgame.server.bugreport;

/**
 * The request was not a usable bug report — mapped to HTTP <b>400</b> by {@link BugReportHandler}.
 * Covers an unparseable or non-object body, a missing/blank {@code text}, a wrongly-typed field,
 * and input past the size caps in {@link BugReportRequest}.
 *
 * <p>Every message names the limit or the field, because the client that hit it is a UI that has to
 * tell a human what to change — "malformed" on its own is not something a user can act on.
 */
public final class BadReportException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public BadReportException(String message) {
        super(message);
    }
}
