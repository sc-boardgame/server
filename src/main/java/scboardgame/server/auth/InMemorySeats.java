package scboardgame.server.auth;

import engine.state.PlayerId;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The bootstrap-time {@link Seats} implementation (architecture.md §6): mints one random,
 * high-entropy bearer token per {@link PlayerId} at construction. Good enough for "the server sits behind a trusted manager/gateway" (architecture.md
 * §6.2); a manager wanting signed/short-lived tokens implements {@link Seats} instead — no
 * handler code changes.
 */
public final class InMemorySeats implements Seats {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final TokenTable table;

    private InMemorySeats(Map<PlayerId, String> tokensByPlayer) {
        this.table = new TokenTable(tokensByPlayer);
    }

    /** Mints one fresh token per entry of {@code players}, in order; duplicate players collapse to one token. */
    public static InMemorySeats mint(List<PlayerId> players) {
        Map<PlayerId, String> byPlayer = new LinkedHashMap<>();
        for (PlayerId player : players) {
            byPlayer.computeIfAbsent(player, unused -> newToken());
        }
        return new InMemorySeats(byPlayer);
    }

    /** 256 bits of {@link SecureRandom}, URL-safe base64-encoded — opaque, unguessable, no structure to parse. */
    private static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    @Override
    public Optional<PlayerId> resolve(String token) {
        return table.resolve(token);
    }

    @Override
    public Map<PlayerId, String> tokensByPlayer() {
        return table.tokensByPlayer();
    }

    @Override
    public void replaceToken(PlayerId player, String token) {
        table.replace(player, token);
    }

    @Override
    public boolean isAi(PlayerId player) {
        return table.isAi(player);
    }

    @Override
    public void setAi(PlayerId player, boolean ai) {
        table.setAi(player, ai);
    }
}
