package scboardgame.server.http;

/** No/invalid bearer token (architecture.md §6, §8) — {@link HttpErrorHandling} maps this to HTTP 401. */
final class UnauthorizedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    UnauthorizedException(String message) {
        super(message);
    }
}
