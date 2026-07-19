package scboardgame.server.codec;

/**
 * A well-formedness failure decoding client JSON into an engine value (architecture.md §4.2): an
 * unknown discriminator, a missing/extra field, an unparseable id, a wrong JSON node type. The
 * inbound path is deliberately strict — it throws this rather than guess or partially construct a
 * {@code Command}, so a malformed request can never reach {@code Engine.reduce} as a half-built
 * value. S3 maps this to an HTTP 400.
 *
 * <p>This is <em>well-formedness</em> only. A command that decodes cleanly but is illegal in the
 * current game state is not a {@code DecodeError}: it flows to {@code reduce} and comes back as a
 * typed {@link engine.command.Rejection}. Legality is the engine's job; this seam only guarantees
 * the shape.
 */
public final class DecodeError extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public DecodeError(String message) {
        super(message);
    }

    public DecodeError(String message, Throwable cause) {
        super(message, cause);
    }
}
