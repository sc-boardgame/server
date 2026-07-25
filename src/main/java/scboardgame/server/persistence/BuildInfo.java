package scboardgame.server.persistence;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

/**
 * The build-injected {@code engine_version}/{@code server_version} stamps for the {@code game}
 * row (persistence/plan.md §7, P1 task 8) — they tell a future reader which build produced an
 * archived game. Resolved at <b>build</b> time (see {@code generateBuildInfo} in {@code
 * build.gradle.kts}, which writes {@code scboardgame-build.properties} onto the classpath from
 * {@code git describe --always --dirty} run against both the server and engine checkouts) rather
 * than at runtime: a container built from a source tarball with no {@code .git} directory must
 * still start, and a runtime {@code git} invocation cannot work from inside a running container in
 * the first place (there is no repository there at all — plan.md §4 hurdle 5's containerized
 * deployment model).
 *
 * <p>Falls back to the literal string {@code "unknown"} — <em>never {@code null}</em> — whenever
 * the properties resource is missing entirely (e.g. a test classpath that never ran the generating
 * task) or a key inside it is absent or blank.
 */
public final class BuildInfo {

    /**
     * The classpath resource {@code generateBuildInfo} writes, at the classpath root — looked up
     * via a {@link ClassLoader} (no leading {@code /}; {@code ClassLoader#getResourceAsStream}
     * resource names are already root-relative, unlike {@code Class#getResourceAsStream}, which
     * would resolve a non-absolute name against the caller's package instead).
     */
    static final String RESOURCE_NAME = "scboardgame-build.properties";

    private static final String ENGINE_VERSION_KEY = "engine.version";
    private static final String SERVER_VERSION_KEY = "server.version";
    private static final String UNKNOWN = "unknown";

    private final String engineVersion;
    private final String serverVersion;

    private BuildInfo(String engineVersion, String serverVersion) {
        this.engineVersion = engineVersion;
        this.serverVersion = serverVersion;
    }

    /** The engine checkout's {@code git describe --always --dirty} at build time, or {@code "unknown"}. */
    public String engineVersion() {
        return engineVersion;
    }

    /** The server checkout's {@code git describe --always --dirty} at build time, or {@code "unknown"}. */
    public String serverVersion() {
        return serverVersion;
    }

    /** Loads {@link #RESOURCE_NAME} from {@code BuildInfo}'s own classloader. Never throws. */
    public static BuildInfo load() {
        return load(BuildInfo.class.getClassLoader());
    }

    /**
     * As {@link #load()}, but resolving the classpath resource through {@code classLoader} — a
     * test seam so {@code BuildInfoTest} can exercise the "resource entirely absent" fallback with
     * a classloader that deliberately has no such resource, without needing a second real
     * classpath/module to engineer that.
     */
    static BuildInfo load(ClassLoader classLoader) {
        Properties properties = new Properties();
        try (InputStream in = classLoader.getResourceAsStream(RESOURCE_NAME)) {
            if (in != null) {
                properties.load(in);
            }
        } catch (IOException e) {
            // A malformed properties file is no more fatal than a missing one: both mean the
            // build-time stamp is unavailable, and this class's whole point is to never let that
            // stop the server from starting — fall through with whatever (possibly nothing)
            // `properties` picked up before the read failed; the blank-or-null keys below become
            // "unknown" either way.
        }
        return new BuildInfo(
                nonBlankOrUnknown(properties.getProperty(ENGINE_VERSION_KEY)),
                nonBlankOrUnknown(properties.getProperty(SERVER_VERSION_KEY)));
    }

    private static String nonBlankOrUnknown(String value) {
        return (value == null || value.isBlank()) ? UNKNOWN : value;
    }
}
