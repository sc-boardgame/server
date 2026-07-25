package scboardgame.server.auth;

import engine.state.PlayerId;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The manager-supplied {@link Seats} implementation: takes seat tokens that were minted
 * <em>elsewhere</em> and binds them, instead of generating its own the way {@link InMemorySeats}
 * does. Selected when {@code SCBG_SEAT_TOKENS} is set
 * ({@code manager/docs/implementation/contracts.md} §2.2).
 *
 * <p>This is the swap {@link Seats} was made an interface for — "so a future manager can swap in
 * signed or short-lived tokens without touching {@code http/} at all"
 * ({@code docs/design/07-identity-and-authorization.md}). Nothing in {@code http/} or {@code
 * stream/} changes; the resolution contract is identical.
 *
 * <h2>Why this matters beyond "the manager already has the tokens"</h2>
 *
 * {@link InMemorySeats} mints fresh tokens in every container, so a resumed game hands out
 * <b>different</b> seat tokens than the container it replaced — a client holding the old one gets
 * 401 and has to obtain a new one out of band. That is documented on {@code ServerMain} as a
 * deliberate consequence of tokens being in-process state. Injected tokens close it: the manager
 * holds the tokens in a Kubernetes {@code Secret}, the same values are handed to every container
 * that ever serves the game, and a restart is invisible to a connected player.
 *
 * <h2>Constant-time resolution is deliberately NOT attempted here</h2>
 *
 * Lookup is a hash-map get, exactly as in {@link InMemorySeats}. Tokens are 256 bits of
 * unguessable randomness with no structure to probe, so the timing signal from a map miss is not a
 * usable oracle; adding a constant-time comparison would be security theatre over the real
 * property, which is entropy.
 */
public final class InjectedSeats implements Seats {

    private final Map<String, PlayerId> byToken;
    private final Map<PlayerId, String> byPlayer;

    private InjectedSeats(Map<String, PlayerId> byToken, Map<PlayerId, String> byPlayer) {
        this.byToken = byToken;
        this.byPlayer = byPlayer;
    }

    /**
     * Binds each supplied token to its seat, preserving iteration order.
     *
     * @param tokensByPlayer one token per seat, already validated against the roster by {@code
     *                       bootstrap.GameConfig} — this class re-checks only what it alone can see.
     * @throws IllegalArgumentException if a token is blank, or if two seats were given the same
     *         token. A shared token is not a cosmetic problem: {@link #resolve} would bind it to
     *         whichever seat happened to be inserted last, so one player would silently be
     *         authorized to act as another.
     */
    public static InjectedSeats of(Map<PlayerId, String> tokensByPlayer) {
        Map<String, PlayerId> byToken = new LinkedHashMap<>();
        Map<PlayerId, String> byPlayer = new LinkedHashMap<>();
        tokensByPlayer.forEach((player, token) -> {
            if (token == null || token.isBlank()) {
                throw new IllegalArgumentException(
                        "seat \"" + player.leader() + "\" was given a blank token");
            }
            PlayerId clash = byToken.putIfAbsent(token, player);
            if (clash != null) {
                throw new IllegalArgumentException(
                        "seats \"" + clash.leader() + "\" and \"" + player.leader() + "\" were given "
                                + "the same token — one player would be able to act as the other");
            }
            byPlayer.put(player, token);
        });
        if (byPlayer.isEmpty()) {
            throw new IllegalArgumentException("no seat tokens supplied");
        }
        return new InjectedSeats(Collections.unmodifiableMap(byToken), Collections.unmodifiableMap(byPlayer));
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
