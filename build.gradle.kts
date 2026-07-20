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
