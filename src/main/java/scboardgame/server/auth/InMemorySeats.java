package scboardgame.server.auth;

import engine.state.PlayerId;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The bootstrap-time {@link Seats} implementation (architecture.md §6): mints one random,
 * high-entropy bearer token per {@link PlayerId} at construction and never changes the mapping
 * afterward. Good enough for "the server sits behind a trusted manager/gateway" (architecture.md
 * §6.2); a manager wanting signed/short-lived tokens implements {@link Seats} instead — no
 * handler code changes.
 */
public final class InMemorySeats implements Seats {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final Map<String, PlayerId> byToken;
    private final Map<PlayerId, String> byPlayer;

    private InMemorySeats(Map<String, PlayerId> byToken, Map<PlayerId, String> byPlayer) {
        this.byToken = byToken;
        this.byPlayer = byPlayer;
    }

    /** Mints one fresh token per entry of {@code players}, in order; duplicate players collapse to one token. */
    public static InMemorySeats mint(List<PlayerId> players) {
        Map<String, PlayerId> byToken = new LinkedHashMap<>();
        Map<PlayerId, String> byPlayer = new LinkedHashMap<>();
        for (PlayerId player : players) {
            if (byPlayer.containsKey(player)) {
                continue;
            }
            String token = newToken();
            byToken.put(token, player);
            byPlayer.put(player, token);
        }
        return new InMemorySeats(Collections.unmodifiableMap(byToken), Collections.unmodifiableMap(byPlayer));
    }

    /** 256 bits of {@link SecureRandom}, URL-safe base64-encoded — opaque, unguessable, no structure to parse. */
    private static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    @Override
    public Optional<PlayerId> resolve(String token) {
        if (token == null || token.isEmpty()) {
            return Optional.empty();
        }
        return Optional.ofNullable(byToken.get(token));
    }

    @Override
    public Map<PlayerId, String> tokensByPlayer() {
        return byPlayer;
    }
}
