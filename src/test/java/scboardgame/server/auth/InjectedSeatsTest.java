package scboardgame.server.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import engine.state.PlayerId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * {@link InjectedSeats} — the manager-supplied token authority. The behavioral contract it shares
 * with {@link InMemorySeats} is tested here directly rather than assumed, because {@code http/} and
 * {@code stream/} resolve seats through the {@link Seats} interface and cannot tell the two apart.
 */
class InjectedSeatsTest {

    private static final PlayerId ONE = new PlayerId("player1");
    private static final PlayerId TWO = new PlayerId("player2");

    private static Map<PlayerId, String> tokens(String first, String second) {
        Map<PlayerId, String> map = new LinkedHashMap<>();
        map.put(ONE, first);
        map.put(TWO, second);
        return map;
    }

    @Test
    void eachSuppliedTokenResolvesToItsOwnSeat() {
        Seats seats = InjectedSeats.of(tokens("token-one", "token-two"));

        assertEquals(Optional.of(ONE), seats.resolve("token-one"));
        assertEquals(Optional.of(TWO), seats.resolve("token-two"));
    }

    @Test
    void theSuppliedTokensAreUsedVerbatimAndNothingIsMinted() {
        // The whole point: the manager holds these values in a Kubernetes Secret and hands the same
        // ones to every container that ever serves this game. A token this class invented instead
        // would 401 the players who already hold the real one.
        Seats seats = InjectedSeats.of(tokens("token-one", "token-two"));

        assertEquals(Map.of(ONE, "token-one", TWO, "token-two"), seats.tokensByPlayer());
    }

    @Test
    void anUnknownTokenResolvesToNoSeat() {
        Seats seats = InjectedSeats.of(tokens("token-one", "token-two"));

        assertTrue(seats.resolve("not-a-token").isEmpty());
    }

    @Test
    void aNullOrEmptyTokenResolvesToNoSeatRatherThanThrowing() {
        // http/BearerAuth hands whatever it found in the header straight through; a missing header
        // must be a 401, not a 500.
        Seats seats = InjectedSeats.of(tokens("token-one", "token-two"));

        assertTrue(seats.resolve(null).isEmpty());
        assertTrue(seats.resolve("").isEmpty());
    }

    @Test
    void twoSeatsSharingOneTokenIsRefused() {
        // Not cosmetic: the map would bind that token to whichever seat was inserted last, so one
        // player would silently be authorized to act as the other. Refusing at construction turns a
        // silent authorization hole into a startup failure.
        IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> InjectedSeats.of(tokens("same-token", "same-token")));
        assertTrue(thrown.getMessage().contains("player1") && thrown.getMessage().contains("player2"),
                thrown.getMessage());
    }

    @Test
    void aBlankTokenIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> InjectedSeats.of(tokens("token-one", "  ")));
    }

    @Test
    void anEmptyRosterIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> InjectedSeats.of(Map.of()));
    }

    @Test
    void tokensByPlayerIsNotMutableByACaller() {
        Seats seats = InjectedSeats.of(tokens("token-one", "token-two"));

        assertThrows(UnsupportedOperationException.class,
                () -> seats.tokensByPlayer().put(ONE, "hijacked"));
    }

    @Test
    void itBehavesTheSameWayInMemorySeatsDoesForTheThingsHandlersRelyOn() {
        // The interface's whole promise is that a handler cannot tell which implementation it has.
        Seats minted = InMemorySeats.mint(java.util.List.of(ONE, TWO));
        Seats injected = InjectedSeats.of(tokens("token-one", "token-two"));

        for (Seats seats : java.util.List.of(minted, injected)) {
            String token = seats.tokensByPlayer().get(ONE);
            assertEquals(Optional.of(ONE), seats.resolve(token));
            assertTrue(seats.resolve(token + "x").isEmpty());
            assertFalse(seats.tokensByPlayer().isEmpty());
        }
    }
}
