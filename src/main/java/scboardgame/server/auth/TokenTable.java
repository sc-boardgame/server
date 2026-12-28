package scboardgame.server.auth;

import engine.state.PlayerId;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Which token opens which seat. Requests read it while {@link #replace} may be changing it. */
final class TokenTable {

    private volatile Map<PlayerId, String> byPlayer;
    private volatile Map<String, PlayerId> byToken;
    private final Set<PlayerId> ai = ConcurrentHashMap.newKeySet();

    /** @throws IllegalArgumentException if a token is blank, or two seats have the same one */
    TokenTable(Map<PlayerId, String> tokensByPlayer) {
        install(tokensByPlayer);
    }

    Optional<PlayerId> resolve(String token) {
        return token == null || token.isEmpty() ? Optional.empty() : Optional.ofNullable(byToken.get(token));
    }

    Map<PlayerId, String> tokensByPlayer() {
        return byPlayer;
    }

    /** @throws IllegalArgumentException as the constructor does, or if there is no such seat */
    synchronized void replace(PlayerId player, String token) {
        if (!byPlayer.containsKey(player)) {
            throw new IllegalArgumentException("there is no seat \"" + player.leader() + "\"");
        }
        Map<PlayerId, String> next = new LinkedHashMap<>(byPlayer);
        next.put(player, token);
        install(next);
    }

    boolean isAi(PlayerId player) {
        return ai.contains(player);
    }

    void setAi(PlayerId player, boolean isAi) {
        if (isAi) {
            ai.add(player);
        } else {
            ai.remove(player);
        }
    }

    private void install(Map<PlayerId, String> tokensByPlayer) {
        Map<String, PlayerId> inverse = new LinkedHashMap<>();
        tokensByPlayer.forEach((player, token) -> {
            if (token == null || token.isBlank()) {
                throw new IllegalArgumentException("seat \"" + player.leader() + "\" was given a blank token");
            }
            PlayerId clash = inverse.putIfAbsent(token, player);
            if (clash != null) {
                throw new IllegalArgumentException(
                        "seats \"" + clash.leader() + "\" and \"" + player.leader() + "\" were given "
                                + "the same token — one player would be able to act as the other");
            }
        });
        byToken = Collections.unmodifiableMap(inverse);
        byPlayer = Collections.unmodifiableMap(new LinkedHashMap<>(tokensByPlayer));
    }
}
