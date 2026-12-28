package scboardgame.server.auth;

import engine.state.PlayerId;
import java.util.Map;
import java.util.Optional;

/**
 * The seat-token authority (architecture.md §6): binds an opaque bearer token to exactly one
 * {@code PlayerId}. This is the <b>only</b> authorization rule S3 implements — a token authorizes
 * acting as, and observing as, its bound player, nothing else. Kept behind this interface (rather
 * than a concrete class handlers call directly) so a future manager can swap in signed or
 * short-lived tokens without touching {@code http/} at all.
 *
 * <p><b>Wire convention:</b> a token travels as {@code Authorization: Bearer <token>} on every
 * request that needs a viewpoint or acts on the caller's behalf ({@code POST /api/commands},
 * {@code GET /api/legal-commands}). Reads that carry no viewpoint ({@code GET /api/status},
 * {@code GET /api/catalog}, {@code GET /api/meta}, {@code GET /api/health}) don't require one.
 */
public interface Seats {

    /** Resolves a bearer token to the {@code PlayerId} it authorizes, or empty if unknown/invalid. */
    Optional<PlayerId> resolve(String token);

    /**
     * Every minted token, keyed by the player it authorizes. Exposed for tests and for a
     * server-side operator to hand tokens out to real clients at startup — never serialized to an
     * HTTP response ({@code GET /api/meta} must not leak tokens; architecture.md §8).
     */
    Map<PlayerId, String> tokensByPlayer();

    /**
     * Gives {@code player}'s seat a new token; the old one stops working at once. For a seat that
     * somebody else takes over.
     *
     * @throws IllegalArgumentException if there is no such seat, or the token is blank or another seat's
     */
    void replaceToken(PlayerId player, String token);

    /** Whether an AI plays this seat, as far as the server was told. */
    boolean isAi(PlayerId player);

    void setAi(PlayerId player, boolean ai);
}
