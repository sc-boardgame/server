package scboardgame.server.http;

import engine.state.PlayerId;
import io.javalin.http.Context;
import scboardgame.server.auth.Seats;

/**
 * Shared {@code Authorization: Bearer <token>} extraction (architecture.md §6, §8): every handler
 * that needs a viewpoint or acting identity resolves it from the token this way, never from a
 * query parameter a caller could spoof.
 */
final class BearerAuth {

    private static final String PREFIX = "Bearer ";

    private BearerAuth() {
    }

    /**
     * Resolves the caller's seat from the request's {@code Authorization} header.
     *
     * @throws UnauthorizedException (mapped to HTTP 401 by {@link HttpErrorHandling}) if the
     *         header is missing/malformed or the token doesn't resolve to a seat.
     */
    static PlayerId requireSeat(Context ctx, Seats seats) {
        String token = extractToken(ctx.header("Authorization"));
        if (token == null) {
            throw new UnauthorizedException(
                    "missing or malformed Authorization header; expected \"Bearer <token>\"");
        }
        return seats.resolve(token)
                .orElseThrow(() -> new UnauthorizedException("unknown or invalid bearer token"));
    }

    private static String extractToken(String header) {
        if (header == null || !header.startsWith(PREFIX)) {
            return null;
        }
        String token = header.substring(PREFIX.length()).trim();
        return token.isEmpty() ? null : token;
    }
}
