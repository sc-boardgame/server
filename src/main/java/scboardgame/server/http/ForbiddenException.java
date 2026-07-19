package scboardgame.server.http;

/**
 * A well-formed command whose own {@code player} component isn't the seat token's player
 * (architecture.md §6: "the one authz rule that matters — you may only issue commands as
 * yourself"). {@link HttpErrorHandling} maps this to HTTP 403.
 */
final class ForbiddenException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    ForbiddenException(String message) {
        super(message);
    }
}
