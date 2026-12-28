package scboardgame.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * P3 task 3's container-configuration precedence, tested as pure functions
 * ({@link ServerMain#resolvePort}/{@link ServerMain#resolveAdminToken}) rather than through the
 * real process environment — a JVM cannot portably mutate its own {@code System.getenv()} (the
 * same reason {@link scboardgame.server.persistence.PersistenceConfig#fromMap} exists as a seam
 * for {@link scboardgame.server.persistence.PersistenceConfig#fromEnvironment}). This needs no
 * Docker and no database: it is ordinary precedence logic, fully exercisable on any machine.
 */
class ServerMainConfigResolutionTest {

    // --- resolvePort ---------------------------------------------------------------------------

    @Test
    void argsZeroWinsOverSCBG_PORT() {
        assertEquals(9999, ServerMain.resolvePort(new String[] {"9999"}, "1234"),
                "args[0] must still override everything else — nothing existing may break");
    }

    @Test
    void scbgPortIsUsedWhenArgsIsEmpty() {
        assertEquals(1234, ServerMain.resolvePort(new String[0], "1234"));
    }

    @Test
    void defaultPortIsUsedWhenNeitherArgsNorSCBG_PORTArePresent() {
        assertEquals(ServerMain.DEFAULT_PORT, ServerMain.resolvePort(new String[0], null));
    }

    @Test
    void aBlankSCBG_PORTIsTreatedAsAbsentRatherThanAParseError() {
        assertEquals(ServerMain.DEFAULT_PORT, ServerMain.resolvePort(new String[0], "   "));
        assertEquals(ServerMain.DEFAULT_PORT, ServerMain.resolvePort(new String[0], ""));
    }

    @Test
    void argsZeroWinsEvenWhenSCBG_PORTIsAbsent() {
        assertEquals(8080, ServerMain.resolvePort(new String[] {"8080"}, null));
    }

    @Test
    void aNonNumericSCBG_PORTStillFailsLoudly() {
        // Same failure mode Integer.parseInt(args[0]) always had — a container with a typo'd
        // SCBG_PORT should fail fast at startup, not silently fall back to the default.
        assertThrows(NumberFormatException.class, () -> ServerMain.resolvePort(new String[0], "not-a-port"));
    }

    // --- resolveAdminToken -----------------------------------------------------------------------

    @Test
    void aSetSCBG_ADMIN_TOKENIsUsedVerbatim() {
        assertEquals("a-manager-supplied-token", ServerMain.resolveAdminToken("a-manager-supplied-token"));
    }

    @Test
    void aRandomTokenIsMintedWhenSCBG_ADMIN_TOKENIsAbsent() {
        String token = ServerMain.resolveAdminToken(null);
        assertTrue(token != null && !token.isBlank(), "a token must still be minted when unset — "
                + "this must never weaken to an empty/absent admin token");
        // 256 bits, URL-safe base64 without padding, same shape as a seat token.
        assertTrue(token.length() >= 40, "must be a real random token, not a short placeholder: " + token);
    }

    @Test
    void aBlankSCBG_ADMIN_TOKENIsTreatedAsAbsentNotAsTheLiteralToken() {
        String token = ServerMain.resolveAdminToken("   ");
        assertNotEquals("   ", token, "a blank env value must never become the actual admin token — "
                + "that would make auth trivially bypassable with a header of spaces");
        assertTrue(!token.isBlank());
    }

    @Test
    void twoMintedTokensDifferSoARandomTokenIsActuallyBeingMintedNotACachedConstant() {
        assertNotEquals(ServerMain.resolveAdminToken(null), ServerMain.resolveAdminToken(null),
                "each call with no override must mint a fresh token — a repeated value here would "
                        + "mean SecureRandom was accidentally bypassed or a token cached across calls");
    }

    @Test
    void anAdminTokenThatWasSetIsNotPrinted() {
        assertFalse(ServerMain.adminTokenToPrint("a-manager-supplied-token", "a-manager-supplied-token")
                .contains("a-manager-supplied-token"));
        assertEquals("minted", ServerMain.adminTokenToPrint(null, "minted"));
        assertEquals("minted", ServerMain.adminTokenToPrint(" ", "minted"));
    }
}
