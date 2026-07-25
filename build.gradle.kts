import java.util.Properties

plugins {
    java
    application
}

java {
    toolchain {
        // Must match the engine's toolchain exactly (see settings.gradle.kts) — a mismatch
        // breaks the composite build.
        languageVersion = JavaLanguageVersion.of(24)
    }
}

application {
    mainClass = "scboardgame.server.ServerMain"
}

repositories {
    mavenCentral()
}

dependencies {
    // The engine, resolved via the composite build + dependencySubstitution in
    // settings.gradle.kts. "sc-boardgame:engine" is a fabricated coordinate — the engine itself
    // declares no group/version yet — substituted onto the included build's root project.
    implementation("sc-boardgame:engine")

    // Javalin logs request-handler exceptions through SLF4J; without a provider they vanish
    // into the NOP logger and a 500 leaves no trace. simple = stderr, zero config.
    runtimeOnly("org.slf4j:slf4j-simple:2.0.17")

    // The engine declares this as `implementation` (non-transitive), but its own public facade
    // (`GameState.newGame`, `Ruleset`) traffics in `PVector`/`PSet` directly, so the server needs
    // it on its own compile classpath too. Pinned to the same version the engine uses.
    implementation("org.pcollections:pcollections:4.0.2")

    // JSON (plan.md §7 decision).
    implementation("com.fasterxml.jackson.core:jackson-databind:2.22.1")

    // HTTP framework, on Jetty; SSE/WebSocket support for the observe channel (plan.md §7).
    implementation("io.javalin:javalin:7.2.2")

    testImplementation(platform("org.junit:junit-bom:5.11.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

    // Facade-ban test (architecture.md §3 / §10).
    testImplementation("com.tngtech.archunit:archunit-junit5:1.4.2")

    // Persistence (docs/implementation/persistence/plan.md). All JDBC use is confined to
    // scboardgame.server.persistence, enforced by ArchitectureTest.
    //
    // slf4j-api: already present transitively on the compile classpath via Javalin/Jetty, but
    // scboardgame.server.persistence (SqlErrors' retry-at-WARN logging) references org.slf4j
    // classes directly, so it is declared explicitly rather than relying on an incidental
    // transitive leak that a future Javalin upgrade could remove.
    implementation("org.slf4j:slf4j-api:2.0.17")
    implementation("org.postgresql:postgresql:42.7.7")
    implementation("com.zaxxer:HikariCP:5.1.0")
    // 10.20.1 already supports PostgreSQL 17 — Flyway's own release notes list "Support
    // PostgreSQL 17" under 10.20.0 (2024-10-16)'s "Database compatibility" section, two patch
    // releases before this pin, so no bump is needed to match server/docker-compose.yml's
    // postgres:17-alpine (P3, verified against Flyway's release notes, not merely assumed —
    // see persistence/phases/p3-containerization.md's "As implemented" note, correction 4).
    implementation("org.flywaydb:flyway-core:10.20.1")
    runtimeOnly("org.flywaydb:flyway-database-postgresql:10.20.1")

    // Pinned at 1.20.4 (P1 plan) shipped a docker-java that hardcoded API negotiation at v1.32.
    // Docker 29.x's daemon rejects anything below v1.40 ("client version 1.32 is too old"), so on
    // this machine (Docker 29.6.2) every container-backed test silently skipped via
    // PostgresTestBase's Docker-availability gate rather than failing loudly.
    //
    // 1.21.4 is the fix, not just a newer number: 2.0.2 first raised the negotiated API version to
    // 1.44 (github.com/testcontainers/testcontainers-java #11216), which broke older Docker Engines
    // that only speak <1.44; 1.21.4 and 2.0.3 both backport the follow-up fix (#11346) that tries
    // 1.44 and falls back to 1.32, so a single build now works against both old and new Docker.
    // 1.21.4's own release notes state exactly this: "This release makes version 1.21.x works with
    // recent Docker Engine changes."
    //
    // Testcontainers 2.x was deliberately NOT chosen even though it carries the identical fix:
    // as of this writing org.testcontainers:postgresql and org.testcontainers:junit-jupiter have no
    // 2.x artifacts published to Maven Central at all (metadata tops out at 1.21.4; the 2.x line
    // only publishes the core `testcontainers` artifact there) — so pulling it in would mean an
    // unpublished/relocated dependency, not just a version bump. 1.21.4 is a same-major, same-module
    // patch release: lowest-risk fix that resolves cleanly via mavenCentral().
    testImplementation("org.testcontainers:postgresql:1.21.4")
    testImplementation("org.testcontainers:junit-jupiter:1.21.4")
}

tasks.withType<JavaCompile>().configureEach {
    options.compilerArgs.add("-Xlint:all")
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
    }
}

// --- Build-injected version stamps (persistence/plan.md P1 task 8) --------------------------
//
// `scboardgame.server.persistence.BuildInfo` reads these two values from the classpath at
// runtime with an "unknown" fallback — deliberately never from a runtime `git` call, because a
// container built from a source tarball has no `.git` directory at all (plan.md §4 hurdle 5).
// So the values must be baked in at *build* time instead, here.
//
// Reuses the exact ancestor-search settings.gradle.kts already performs to locate the sibling
// `rulesEngine` checkout (that logic isn't exposed as an extra property from the settings script,
// so it's duplicated rather than threaded through — both copies are short and unlikely to drift,
// and settings.gradle.kts already documents why the search walks upward rather than assuming a
// fixed relative path).
val engineDirForBuildInfo: File? = generateSequence(rootDir) { it.parentFile }
    .map { File(it, "rulesEngine") }
    .firstOrNull { File(it, "settings.gradle.kts").exists() }

val buildInfoOutputDir = layout.buildDirectory.dir("generated/resources/buildInfo")

val generateBuildInfo by tasks.registering {
    // No declared inputs: `git describe` isn't a function of any single tracked file Gradle can
    // cheaply hash (the worktree's `.git` is itself a one-line pointer file, not the real repo
    // directory), so this task's up-to-dateness is simply "did I run before and did nobody delete
    // my output" — which is exactly what "cacheable, does not force a rebuild every run" (task 8)
    // needs: it runs once per `clean`, not once per `build` invocation.
    outputs.dir(buildInfoOutputDir)

    val serverDir = rootDir
    val engineDir = engineDirForBuildInfo

    doLast {
        val properties = Properties()
        properties.setProperty("server.version", gitDescribe(serverDir))
        properties.setProperty("engine.version", engineDir?.let { gitDescribe(it) } ?: "unknown")

        val outputFile = buildInfoOutputDir.get().asFile.resolve("scboardgame-build.properties")
        outputFile.parentFile.mkdirs()
        outputFile.outputStream().use {
            properties.store(it, "Generated by :generateBuildInfo — do not edit; see BuildInfo.java")
        }
    }
}

// Wires the generated properties file onto the classpath at the root (so
// `BuildInfo`'s classloader-relative lookup of "scboardgame-build.properties" finds it), and —
// because this Provider is derived from generateBuildInfo's own outputs — makes every consumer
// (compileJava/processResources/jar/test) depend on that task automatically, with no explicit
// `dependsOn` needed.
sourceSets.main {
    output.dir(generateBuildInfo.map { buildInfoOutputDir.get().asFile })
}

/**
 * `git describe --always --dirty` against `dir`, or the literal string `"unknown"` if `git` is
 * unavailable, `dir` isn't inside a git repository, or the process otherwise fails — this must
 * never fail the build merely because the machine building it lacks `git` or a `.git` directory
 * (e.g. a build from a source tarball with the `.git` directory stripped).
 */
fun gitDescribe(dir: File): String {
    return try {
        // providers.exec (not the deprecated Project.exec) — the current, configuration-cache
        // friendly way to run an external process from a build script.
        val execOutput = providers.exec {
            workingDir(dir)
            commandLine("git", "describe", "--always", "--dirty")
            isIgnoreExitValue = true
        }
        if (execOutput.result.get().exitValue == 0) {
            execOutput.standardOutput.asText.get().trim().ifBlank { "unknown" }
        } else {
            "unknown"
        }
    } catch (e: Exception) {
        "unknown"
    }
}
