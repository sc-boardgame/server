package scboardgame.server.bootstrap;

import io.javalin.http.Context;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * The admin gate: a distinct {@code X-Admin-Token} header, never the seat-token {@code
 * Authorization} header (architecture.md §6 reserves that for player identity).
 */
public final class AdminAuth {

    /** The admin token header. */
    public static final String HEADER = "X-Admin-Token";

    private final String token;

    public AdminAuth(String token) {
        this.token = token;
    }

    /** @throws AdminUnauthorizedException (HTTP 401) unless the request carries the admin token */
    public void require(Context ctx) {
        String provided = ctx.header(HEADER);
        if (token == null || provided == null || !MessageDigest.isEqual(
                provided.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8))) {
            throw new AdminUnauthorizedException("missing or invalid " + HEADER);
        }
    }

    /** Mapped to HTTP 401 by {@link AdminHandlers#register}. */
    static final class AdminUnauthorizedException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        AdminUnauthorizedException(String message) {
            super(message);
        }
    }
}
