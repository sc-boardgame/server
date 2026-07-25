package scboardgame.server.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.net.URL;
import java.net.URLClassLoader;
import org.junit.jupiter.api.Test;

/**
 * {@link BuildInfo} (P1 task 8 / "Tests to write"): its values must be non-null and, whenever the
 * generating Gradle task actually ran (as it does for this very test run — {@code
 * generateBuildInfo} is wired as an input to {@code processResources}/{@code compileJava}), be
 * non-blank real values rather than the {@code "unknown"} fallback.
 */
class BuildInfoTest {

    @Test
    void loadReturnsNonNullNonBlankValuesWhenTheResourceIsOnTheClasspath() {
        BuildInfo info = BuildInfo.load();

        assertNotNull(info.engineVersion());
        assertNotNull(info.serverVersion());
        assertFalse(info.engineVersion().isBlank(), "must never be blank — \"unknown\" or a real value");
        assertFalse(info.serverVersion().isBlank());
    }

    @Test
    void fallsBackToExactlyUnknownWhenTheResourceIsAbsentFromTheClasspath() {
        // A classloader with no delegation parent and an empty URL search path finds nothing at
        // all, unlike a normal test classpath, which always has the real generated resource at its
        // root — this is the only reliable way to exercise the "resource entirely missing"
        // fallback without an actual second module/classpath that lacks it.
        try (URLClassLoader empty = new URLClassLoader(new URL[0], null)) {
            BuildInfo info = BuildInfo.load(empty);

            assertEquals("unknown", info.engineVersion());
            assertEquals("unknown", info.serverVersion());
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
