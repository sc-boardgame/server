rootProject.name = "sc-board-game-server"

// --- Engine linkage (S0) -----------------------------------------------------------------
//
// Intended sibling layout (a normal checkout, not this worktree):
//   sc-boardgame/
//     server/         <- this project
//     rulesEngine/     <- the engine, sibling repo
//
// This project is also built from git worktrees nested arbitrarily deep under `server/`
// (e.g. `server/.claude/worktrees/<name>`), so `rulesEngine` cannot be found by a literal
// relative path like "../rulesEngine". Instead we walk up from this project's root directory
// looking for an ancestor directory that itself contains a sibling `rulesEngine/` with a
// `settings.gradle.kts` in it. That works uniformly from the plain sibling layout and from any
// worktree depth.
//
// The engine deliberately declares no `group`/`version` in its own settings.gradle.kts (it is
// still pre-publish), so it cannot be depended on by real Maven coordinates. We use Gradle's
// composite-build dependency substitution instead: `build.gradle.kts` depends on the fabricated
// coordinate "sc-boardgame:engine", and the `dependencySubstitution` block below maps that
// coordinate onto the included build's root project. This picks up engine changes live during
// development with no publishing step.
//
// Fallback once the engine stabilizes and starts publishing: give the engine a real
// `group`/`version`, publish it (e.g. to a local Maven repo or an internal repository), drop the
// `includeBuild` below, and replace the `implementation("sc-boardgame:engine")` dependency in
// build.gradle.kts with the real coordinates (e.g. "sc-boardgame:engine:1.0.0"). No other source
// change is required because the fabricated coordinate string can simply become the real one.
val engineDir = generateSequence(rootDir) { it.parentFile }
    .map { java.io.File(it, "rulesEngine") }
    .firstOrNull { java.io.File(it, "settings.gradle.kts").exists() }
    ?: error(
        "rulesEngine not found in any ancestor of $rootDir. Expected a sibling checkout, e.g. " +
            "sc-boardgame/{server,rulesEngine}, or this project nested under sc-boardgame/server/..."
    )

includeBuild(engineDir) {
    dependencySubstitution {
        substitute(module("sc-boardgame:engine")).using(project(":"))
    }
}
