package scboardgame.server.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * {@link PersistenceConfig} (P1 task 5 / "Tests to write"): every case here goes through {@link
 * PersistenceConfig#fromMap(Map)}, the test seam that stands in for the real process environment
 * ({@link PersistenceConfig#fromEnvironment()} just calls {@code fromMap(System.getenv())}) — a
 * JVM cannot portably mutate its own environment, so a real {@code SCBG_PERSISTENCE=postgres}
 * environment variable can't be set up per-test-case here.
 */
class PersistenceConfigTest {

    @Test
    void defaultModeIsMemoryWithAnEmptyEnvironment() {
        PersistenceConfig config = PersistenceConfig.fromMap(Map.of());
        assertEquals(PersistenceConfig.Mode.MEMORY, config.mode(),
                "SCBG_PERSISTENCE unset must default to MEMORY (plan.md §6 decision 5) "
                        + "so the existing suite and the local dev loop never need a database");
    }

    @Test
    void explicitMemoryAndFileModesParse() {
        assertEquals(PersistenceConfig.Mode.MEMORY,
                PersistenceConfig.fromMap(Map.of("SCBG_PERSISTENCE", "memory")).mode());
        assertEquals(PersistenceConfig.Mode.FILE,
                PersistenceConfig.fromMap(Map.of("SCBG_PERSISTENCE", "file")).mode());
        // Case-insensitive, since environment variables are conventionally set by hand.
        assertEquals(PersistenceConfig.Mode.MEMORY,
                PersistenceConfig.fromMap(Map.of("SCBG_PERSISTENCE", "MEMORY")).mode());
    }

    @Test
    void postgresModeWithAUrlParsesEveryField() {
        UUID gameId = UUID.randomUUID();
        PersistenceConfig config = PersistenceConfig.fromMap(Map.of(
                "SCBG_PERSISTENCE", "postgres",
                "SCBG_DB_URL", "jdbc:postgresql://postgres:5432/scboardgame",
                "SCBG_DB_USER", "scbg",
                "SCBG_DB_PASSWORD", "s3cret",
                "SCBG_GAME_ID", gameId.toString(),
                "SCBG_DB_MIGRATE", "true"));

        assertEquals(PersistenceConfig.Mode.POSTGRES, config.mode());
        assertEquals("jdbc:postgresql://postgres:5432/scboardgame", config.url());
        assertEquals("scbg", config.user());
        assertEquals("s3cret", config.password());
        assertEquals(gameId, config.gameId().orElseThrow());
        assertTrue(config.migrate());
    }

    @Test
    void migrateDefaultsToFalseWhenUnset() {
        PersistenceConfig config = PersistenceConfig.fromMap(Map.of(
                "SCBG_PERSISTENCE", "postgres", "SCBG_DB_URL", "jdbc:postgresql://x/y"));
        assertFalse(config.migrate(), "SCBG_DB_MIGRATE unset must default to false (plan.md §8: "
                + "validate-and-fail-fast is the safe default, not silently applying migrations)");
    }

    @Test
    void gameIdIsAbsentWhenUnset() {
        PersistenceConfig config = PersistenceConfig.fromMap(Map.of());
        assertTrue(config.gameId().isEmpty(),
                "no SCBG_GAME_ID means fresh provisioning (plan.md §8), not an absent-but-present id");
    }

    @Test
    void postgresModeWithoutAUrlFailsFastNamingTheMissingVariable() {
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> PersistenceConfig.fromMap(Map.of("SCBG_PERSISTENCE", "postgres")));
        assertTrue(failure.getMessage().contains("SCBG_DB_URL"),
                "the failure must name the missing variable, not surface as an NPE three layers "
                        + "down inside Database.open: " + failure.getMessage());
    }

    @Test
    void postgresModeWithABlankUrlAlsoFailsFast() {
        assertThrows(IllegalStateException.class, () -> PersistenceConfig.fromMap(Map.of(
                "SCBG_PERSISTENCE", "postgres", "SCBG_DB_URL", "   ")));
    }

    @Test
    void unrecognizedPersistenceModeFailsFastNamingTheValue() {
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> PersistenceConfig.fromMap(Map.of("SCBG_PERSISTENCE", "oracle")));
        assertTrue(failure.getMessage().contains("oracle"));
    }

    @Test
    void toStringNeverContainsThePassword() {
        PersistenceConfig config = PersistenceConfig.fromMap(Map.of(
                "SCBG_PERSISTENCE", "postgres",
                "SCBG_DB_URL", "jdbc:postgresql://postgres:5432/scboardgame",
                "SCBG_DB_USER", "scbg",
                "SCBG_DB_PASSWORD", "correct-horse-battery-staple"));

        String printed = config.toString();
        assertFalse(printed.contains("correct-horse-battery-staple"),
                "PersistenceConfig.toString() must redact the password — it ends up in a startup "
                        + "log line: " + printed);
        // The other fields should still be visible — this is a redaction, not a black hole.
        assertTrue(printed.contains("scbg"));
        assertTrue(printed.contains("POSTGRES"));
    }

    @Test
    void toStringHandlesANullPasswordWithoutThrowing() {
        PersistenceConfig config = PersistenceConfig.fromMap(Map.of());
        assertEquals(null, config.password());
        // Must not throw a NullPointerException just because MEMORY mode never set a password.
        String printed = config.toString();
        assertTrue(printed.contains("password="));
    }
}
