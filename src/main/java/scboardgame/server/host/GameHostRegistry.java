package scboardgame.server.host;

import engine.state.PlayerId;
import engine.state.Ruleset;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import scboardgame.server.auth.Seats;

/**
 * S6's provisioning seam: the one mutable indirection a running process needs so {@code POST
 * /admin/bootstrap} can hand it a freshly-provisioned game without restarting the process or
 * re-wiring every HTTP handler. {@code http.CommandHandler}/{@code http.ReadHandlers} resolve
 * {@link #current()} fresh on every request rather than capturing a {@code GameHost}/{@code Seats}
 * at construction time, so a swap here is visible to the very next request those handlers serve.
 *
 * <p><b>Startup contract:</b> {@code ServerMain.start} always populates this with one eagerly-built
 * {@link Session} at startup (S1–S5's unchanged pre-provisioned behavior — every existing test
 * keeps working exactly as before, since nothing ever calls {@link #replace} unless a test itself
 * hits {@code POST /admin/bootstrap}). Only {@code bootstrap.AdminHandlers}, behind the admin gate,
 * ever calls {@link #replace}.
 *
 * <p><b>Known scope limitation:</b> {@code http.ViewHandler} and {@code stream.SseChannel} are
 * <em>not</em> wired through this registry — they still capture the initially-provisioned {@code
 * GameHost}/{@code Seats} directly at {@code ServerMain.start} time (unchanged from S5), the same
 * way S1–S5's tests already construct them. A game replaced via {@code POST /admin/bootstrap} is
 * therefore immediately visible to {@code POST /api/commands} and every {@code GET /api/*} read
 * endpoint, but {@code GET /api/view} and the {@code GET /api/events} SSE stream keep observing
 * whatever game was live at process startup until the process restarts. Extending those two to the
 * same registry-based indirection is a natural, isolated follow-up (they'd need the same "resolve
 * fresh per request/per connection" treatment) — deliberately out of scope here to keep this
 * phase's blast radius on S1–S5's already-passing {@code SseChannelTest}/{@code SseReconnectTest}
 * (which construct both directly, against a bare {@code GameHost}/{@code Seats} pair) at zero.
 */
public final class GameHostRegistry {

    /** Everything one "live game" bundles — the host, its seat tokens, its roster/ruleset, and its id. */
    public record Session(GameHost host, Seats seats, List<PlayerId> players, Ruleset ruleset, String gameId) {
    }

    private final AtomicReference<Session> current;

    public GameHostRegistry(Session initial) {
        this.current = new AtomicReference<>(initial);
    }

    /** The currently live session. Read fresh on every request — never cache the result across requests. */
    public Session current() {
        return current.get();
    }

    /**
     * Swaps in a freshly-bootstrapped {@code Session} ({@code POST /admin/bootstrap}), closing the
     * previous session's {@code GameHost} (shutting its writer thread down) once it is no longer
     * reachable through this registry. A request that had already read the previous {@link
     * #current()} before this call keeps its own captured {@code Session} reference and is
     * unaffected by the swap for the remainder of that one request; a very rare race exists where
     * such a request's {@code GameHost.submit} call is still in flight the instant the old writer's
     * graceful {@code shutdown()} runs — {@code GameHost.close()}'s own {@code awaitTermination}
     * lets an already-submitted task finish rather than aborting it, so this does not lose or
     * corrupt a commit, but a brand-new {@code submit} racing the very edge of the swap could see a
     * rejected-execution failure. Acceptable for a first-version, operator-driven admin action —
     * not a scenario {@code POST /admin/bootstrap} is expected to hit under real concurrent load.
     */
    public void replace(Session next) {
        Session previous = current.getAndSet(next);
        if (previous != null) {
            previous.host().close();
        }
    }
}
