# S0 — Scaffolding, engine linkage, and the facade ban

> Phase 0 of the [server implementation plan](../plan.md). **Critical path.** No dependencies.
> Unblocks every later phase.

## Goal

A compiling server project that resolves the engine as a dependency and **enforces the one
load-bearing dependency rule from day one**: the server may touch the engine only through its
public facade and public sealed value types, never an internal. Everything else in the plan leans
on that rule holding, so it is made mechanical (a build-failing test) before any real code exists.

## Depends on / unblocks

- **Depends on:** nothing.
- **Unblocks:** S1 (needs the `host/` package + engine on the classpath), all others transitively.

## Engine surface touched

None at runtime yet. The build must resolve the engine artifact and the server must be able to
`import engine.Engine;` and construct `new EngineImpl(catalog)` in a smoke test. The engine lives at
`../rulesEngine` (sibling repo), builds with Gradle Kotlin DSL, and targets **Java 24**.

## Tasks

1. **`build.gradle.kts` + `settings.gradle.kts`.**
   - Java toolchain pinned: `java { toolchain { languageVersion = JavaLanguageVersion.of(24) } }`
     (match the engine exactly — a mismatch breaks the composite build; the engine already hit
     this, see its `build.gradle.kts` JavaExec toolchain note).
   - JUnit 5 (`useJUnitPlatform()`), a JSON library (Jackson — decided in the [plan §7](../plan.md#7-open-decisions-to-make-before-s0)),
     and the HTTP framework (Javalin — same).
   - Engine linkage via a **composite build**: in `settings.gradle.kts`,
     `includeBuild("../rulesEngine")`, then depend on the engine's published coordinates in
     `build.gradle.kts` (`implementation("<engine-group>:<engine-name>")` — read the coordinates
     out of `../rulesEngine/build.gradle.kts` / `settings.gradle.kts`). Document the published-jar
     fallback in a comment for when the engine stabilizes.
2. **Package skeleton** under `src/main/java/` (per [architecture §3](../../architecture.md#3-module--build-layout)):
   `host/`, `http/`, `codec/`, `stream/`, `auth/`, `bootstrap/`, and a `ServerMain.java` stub
   (`main` that does nothing yet, or prints a banner). Add a `package-info.java` to each package
   stating its one responsibility.
3. **The facade-ban test** (`src/test/java/.../ArchitectureTest.java`). Prefer **ArchUnit**
   (`com.tngtech.archunit:archunit-junit5`); a hand-rolled import scanner over `src/main/java` is
   an acceptable zero-dep fallback. The rule: **no class in the server's main sources may depend on**
   any of these engine internal packages —
   - `engine.reduce..` (and `engine.reduce.decider..`, `engine.reduce.applier..`)
   - any engine package that isn't one of the allowed public surfaces:
     `engine` (facade: `Engine`, `EngineImpl`, `ReduceResult`), `engine.command`, `engine.event`,
     `engine.view`, `engine.state` (this is where `Rng` actually lives — the record is
     `engine.state.Rng`), `engine.catalog`, `engine.rng` (the `Prng` stepping utility; public
     main-source but arguably an impl detail — allow-listed for now, unused so far), `engine.rules`
     (for `RuleId`), `engine.query` (for id/enum types like `GridCoordinate` the codec needs).
   - Frame it as an allow-list (`onlyDependOnClassesThat().resideInAnyPackage(<allowed>...)`), not a
     deny-list, so a new engine internal package is banned by default.
4. **A smoke test** that constructs `new EngineImpl(engine.catalog.CatalogFixtures.m1Stub())` and
   asserts it's non-null, proving the engine resolves on the classpath. `CatalogFixtures.m1Stub()`
   is public **main-source** (`engine.catalog`, not test scope) and, despite the "stub" name, holds
   the real base-game catalog after M6.10 (real 12-planet galaxy, real decks) — so it is the
   server's canonical `Catalog` source today.

## Tests to write

- `ArchitectureTest`: the facade-ban rule (task 3). **Prove it bites:** add a throwaway class that
  imports `engine.reduce.decider.Decider` under a test-only source set (or a temporarily-added and
  then-removed class) and confirm the rule *fails*, then delete it. A ban that can't fail is worse
  than none.
- `EngineLinkageSmokeTest`: constructs `EngineImpl`, asserts non-null (task 4).

## Exit checklist

- [ ] `./gradlew build` compiles the empty server against the composite-built engine.
- [ ] The package skeleton and `package-info.java` files exist per architecture §3.
- [ ] `ArchitectureTest` passes on the clean tree **and** provably fails when fed an illegal import.
- [ ] `EngineLinkageSmokeTest` constructs an `EngineImpl` and passes.

## Notes / open decisions

- Confirm the engine's Gradle coordinates before writing the dependency line — read them from
  `../rulesEngine/settings.gradle.kts`; don't guess the group/name.
- **Catalog access is not a blocker** (verified): `CatalogFixtures.m1Stub()` is public main-source
  and carries real base-game data. Its misleading name is worth a one-line request to the engine
  team later (a `Catalog.baseGame()` alias), but nothing here waits on it.

---

## As implemented (S0 — done)

Shipped in commit "S0: server scaffolding, engine composite-build linkage, facade ban". Green:
`./gradlew build` → `BUILD SUCCESSFUL`, `ArchitectureTest` + `EngineLinkageSmokeTest` pass.

- **Root package:** `scboardgame.server`, sub-packages `host`/`http`/`codec`/`stream`/`auth`/
  `bootstrap` (each with a `package-info.java`), plus `ServerMain` (banner stub).
- **Engine linkage — the load-bearing detail.** The engine declares **no `group`/`version`** (its
  `settings.gradle.kts` sets only `rootProject.name`), so it can't be referenced by real Maven
  coordinates. Resolved with a composite build using **explicit dependency substitution**:
  `settings.gradle.kts` finds the engine by walking up ancestor directories for a sibling
  `rulesEngine/` (so it works from a plain sibling checkout *and* from a nested git worktree, where
  a literal `../rulesEngine` fails), then
  `includeBuild(engineDir) { dependencySubstitution { substitute(module("sc-boardgame:engine")).using(project(":")) } }`.
  `build.gradle.kts` depends on the fabricated coordinate `implementation("sc-boardgame:engine")`.
  Published-jar fallback documented in `settings.gradle.kts`.
- **Facade ban:** ArchUnit **allow-list** (not deny-list) of the engine public packages above;
  `engine.reduce..`/`engine.effect..` banned by omission. Proven to bite (an
  `import engine.reduce.decider.Decider` throwaway failed the test, then was removed).
- **Deps chosen:** Jackson `2.22.1`, **Javalin `7.2.2`** (Javalin has moved to a 7.x major since the
  plan was written — noted for S3), JUnit `5.11.3` (matched to engine), ArchUnit `1.4.2`.
- **Doc correction applied:** `Rng` lives in `engine.state`, not `engine.rng` (fixed in Task 3's
  allow-list above); `engine.rng` holds the `Prng` utility.
