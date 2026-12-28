package scboardgame.server.auth;

import engine.state.PlayerId;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Which token opens which seat. Requests read it while {@link #replaceToken} may be changing it. */
abstract class TokenTable implements Seats {

    private volatile Map<PlayerId, String> byPlayer;
    private volatile Map<String, PlayerId> byToken;
    private final Set<PlayerId> ai = ConcurrentHashMap.newKeySet();

    /** @throws IllegalArgumentException if a token is blank, or two seats have the same one */
    TokenTable(Map<PlayerId, String> tokensByPlayer) {
        install(tokensByPlayer);
    }

    @Override
    public final Optional<PlayerId> resolve(String token) {
        return token == null || token.isEmpty() ? Optional.empty() : Optional.ofNullable(byToken.get(token));
    }

    @Override
    public final Map<PlayerId, String> tokensByPlayer() {
        return byPlayer;
    }

    /** @throws IllegalArgumentException as the constructor does, or if there is no such seat */
    @Override
    public final synchronized void replaceToken(PlayerId player, String token) {
        if (!byPlayer.containsKey(player)) {
            throw new IllegalArgumentException("there is no seat \"" + player.leader() + "\"");
        }
        Map<PlayerId, String> next = new LinkedHashMap<>(byPlayer);
        next.put(player, token);
        install(next);
    }

    @Override
    public final boolean isAi(PlayerId player) {
        return ai.contains(player);
    }

    @Override
    public final void setAi(PlayerId player, boolean isAi) {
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
