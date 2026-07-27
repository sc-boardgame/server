# 9. Build, modules & layout

## Package layout

The server is a single Gradle project; root package `scboardgame.server`. Packages map one-to-one to
the concerns in this folder:

```
src/main/java/scboardgame/server/
  ServerMain.java     # wires a GameHost + Seats + Javalin app together and starts listening
  host/               # GameHost, the single-writer pipeline, Journal/InMemoryJournal/DurableJournal,
                      #   JournalFold, GameSnapshot, Subscriber, GameStatus, GameHostRegistry (ch. 2, 6)
  codec/              # IdCodec, OutboundJson, CommandCodec, CatalogJson, RulesetCodec, DecodeError (ch. 3)
  http/               # CommandHandler, ReadHandlers, ViewHandler, BearerAuth, HttpErrorHandling  (ch. 4, 5)
  stream/             # SseChannel — the SSE transport                                         (ch. 5)
  auth/               # Seats, InMemorySeats, CommandActor                                      (ch. 7)
  bootstrap/          # Bootstrap (newGame provisioning) + AdminHandlers                        (ch. 6, 7)
  bugreport/          # BugReportConfig, BugReportHandler, IssueAssembler, ReportContext,
                      #   GitHubIssues + HttpGitHubIssues, RateLimit, Redaction — the ONLY
                      #   package that ever holds the GitHub PAT                              (ch. 4)
  persistence/        # PersistenceConfig, Database, SqlErrors, BuildInfo, PostgresJournal,
                      #   GameRegistry, JournalFencedException, PersistenceException,
                      #   CompletionRecorder — the ONLY package permitted to touch JDBC       (ch. 6)
```

**Framework isolation:** only `http/`, `stream/`, `bootstrap/`'s and `bugreport/`'s handler classes,
and `ServerMain`
import Javalin/Jetty. `host/` and `codec/` are framework-agnostic — the framework choice is reversible
and scoped to those packages. Each package carries a `package-info.java` stating its one
responsibility.

**JDBC confinement (persistence P1), enforced the same way as the facade ban:**
`ArchitectureTest.jdbcIsConfinedToThePersistencePackage` (ArchUnit) forbids any class outside
`scboardgame.server.persistence` from depending on `java.sql..`, `javax.sql..`, `org.postgresql..`,
`com.zaxxer.hikari..`, or `org.flywaydb..` — no handler, host, or codec class anywhere else ever
touches a `Connection`. Proven to bite two ways: an automated in-memory `JavaClasses` fixture
(`theJdbcConfinementRuleBitesWhenAnOutsideClassImportsSql`, a permanent regression test), and a
one-time manual proof during implementation (a temporary `java.sql.Connection` field added to
`host.GameHostRegistry`, confirmed to fail the rule with the exact violation message, then reverted
with `git diff` showing no residual change). This is also *why* `persistence.PersistenceException`
exists (ch. 6): a method declaring `throws SQLException` would force that dependency on every caller
across the package boundary, so every `persistence` entry point wraps `SQLException` into the
unchecked `PersistenceException` before it can cross.

## Toolchain

Java **24**, matching the engine exactly (`java { toolchain { languageVersion =
JavaLanguageVersion.of(24) } }`). A toolchain mismatch breaks the composite build, so this is pinned.
Compilation uses `-Xlint:all`. (Note: the server does *not* rely on `-parameters`; the codec uses
`getRecordComponents()` — ch. 3.)

## Engine linkage — the composite build

The engine is a **sibling repo** (`rulesEngine/`), consumed via a Gradle **composite build** so engine
changes are picked up live during development with no publishing step. Two non-obvious details make
this robust:

1. **The engine declares no `group`/`version`** (its `settings.gradle.kts` sets only
   `rootProject.name`). So it can't be referenced by real Maven coordinates. `settings.gradle.kts` uses
   explicit **dependency substitution**: `build.gradle.kts` depends on the fabricated coordinate
   `implementation("sc-boardgame:engine")`, and the substitution maps it onto the included build's root
   project.
2. **The engine is located by walking up ancestor directories** for a sibling `rulesEngine/` containing
   a `settings.gradle.kts`, rather than a literal `../rulesEngine`. This resolves from both a normal
   sibling checkout *and* a nested git worktree (where `../rulesEngine` would not exist).

**Published-jar fallback** (documented in `settings.gradle.kts`): once the engine stabilizes and starts
publishing, give it a real `group`/`version`, drop the `includeBuild`, and replace the fabricated
coordinate with the real one — no other source change needed.

### The container build's parent-directory constraint (persistence P3)

Ancestor-searching for `rulesEngine/` (point 2 above) is exactly what makes `server/Dockerfile`
**unbuildable from a `server/`-only context**: `docker build -f server/Dockerfile .` must be run from
the **parent** directory containing both `server/` and `rulesEngine/` as siblings
(`sc-boardgame/`), never from `server/` itself — a build whose context is `server/` alone has no
ancestor containing `rulesEngine/settings.gradle.kts` for the composite build to find, and fails at
Gradle **configuration** time, before compiling a single source file. This is `settings.gradle.kts`'s
own `error(...)` call firing, not a container-specific concern — it is the identical failure mode a
local build would hit if run from the wrong directory, just encountered for the first time inside a
Docker build stage. `Dockerfile`'s own header comment states the required invocation
(`docker build -f server/Dockerfile .` from `sc-boardgame/`), and `docker-compose.yml` sets
`build.context: ..` relative to its own location (`server/`) for the same reason.

One consequence worth naming: `sc-boardgame/` (the build context root) is **not itself a git
repository** — `server/` and `rulesEngine/` are two independent checkouts, each with its own `.git`.
A single `COPY .git .git` (the shape a monorepo layout would need) does not work here; `Dockerfile`
copies each checkout's `.git` to its own path instead (`COPY server/.git server/.git` /
`COPY rulesEngine/.git rulesEngine/.git`), matching where `generateBuildInfo`'s `git describe` calls
actually look. This build-context requirement, and the Dockerfile/Compose/`Dockerfile.dockerignore` mechanics
around it, have been confirmed against a real Docker build: a parent-context build succeeded
(context transferred measured at 17.61 MB against ~5.6 GB of sibling decoys — the allowlist
genuinely bites), and a `server/`-only context build fails, though one layer earlier than this
doc's own prose predicts — see the persistence plan's P3 phase doc
(`docs/implementation/persistence/phases/p3-containerization.md`) for the exact error and the
correction.

## Dependencies

Kept lean, honoring the engine's ethos:

- **Jackson** (`jackson-databind`) — inbound/outbound JSON (the engine's hand-rolled catalog JSON is
  one-directional; the server needs real parsing).
- **Javalin** (7.x, on Jetty) — small embedded server with first-class SSE/WebSocket support; fits the
  one-process-per-game model's fast startup better than a heavyweight framework.
- **pcollections** — the engine facade exposes `PVector`/`PSet` in its public signatures but declares
  the dependency as non-transitive `implementation`, so the server declares its own (version-matched).
- **JUnit 5** + **ArchUnit** (the facade-ban test, and its JDBC-confinement sibling above) — test
  scope.

**Added by persistence P1–P2** — all confined to `persistence/` by the ArchUnit rule above:

- **`org.postgresql:postgresql:42.7.7`** — the JDBC driver.
- **`com.zaxxer:HikariCP:5.1.0`** — the connection pool (`Database`, ch. 6).
- **`org.flywaydb:flyway-core:10.20.1`** + **`org.flywaydb:flyway-database-postgresql:10.20.1`**
  (`runtimeOnly`) — schema migration. The separate Postgres dialect module is genuinely required by
  Flyway 10, not merely recommended; the build does not resolve `V1__initial_persistence.sql` against
  Postgres without it.
- **`org.testcontainers:postgresql:1.21.4`** + **`org.testcontainers:junit-jupiter:1.21.4`**
  (`testImplementation`) — the Docker-backed test harness (`PostgresTestBase`, ch. 10). Bumped from
  1.20.4 after Docker 29 rejected its docker-java's API negotiation outright (it tried API 1.32;
  Docker 29 requires ≥1.40); 1.21.4 tries 1.44 first and falls back to 1.32, so older engines still
  work. Stayed on the 1.x line deliberately — Maven Central publishes no 2.x artifacts for the
  `postgresql`/`junit-jupiter` modules, so 2.x would be a relocated dependency graph, not a version
  bump.
- **`org.slf4j:slf4j-api`** — added explicitly on the **compile** classpath for `SqlErrors`' WARN-level
  retry logging; it was already present transitively (Javalin/Jetty pull it in), but a class that
  references `Logger`/`LoggerFactory` directly needs it declared, not leaked in incidentally through
  a dependency that could change.

All four Postgres-adjacent dependencies (plus `slf4j`) needed their own entries in `ArchitectureTest`'s
facade-ban allow-list alongside the JDBC-confinement rule itself — otherwise the facade ban would
reject `persistence/` for depending on a library the server hasn't declared, on top of the
confinement rule governing *which* package may depend on it at all.

## Build-injected version stamps

`game.engine_version` and `game.server_version` (ch. 6's schema) tell a future reader which build
produced an archived game. `build.gradle.kts`'s `generateBuildInfo` task writes
`scboardgame-build.properties` onto the classpath at build time, running `git describe --always
--dirty` against **both** checkouts — the server's own `rootDir` and the composite-build-discovered
`rulesEngine` directory — and catching every failure to fall back to the literal string `"unknown"`
rather than failing the build. `persistence.BuildInfo.load()` reads the resource off the classpath
(via a `ClassLoader`, not a `Class` — the resource name must be root-relative, and `Class#getResourceAsStream`
with a non-absolute name resolves against the caller's package instead) with the same `"unknown"`
fallback if the resource or a key inside it is missing. Resolving at **build** time, not runtime, is
deliberate: a container has no `.git` at all inside it, so a runtime `git` invocation cannot work —
and, concretely, a build issued from inside this very git *worktree* (whose `server/.git` is a
one-line pointer file, not a real repository) degrades gracefully to `server.version=unknown` rather
than failing.

## Building & running

- `./gradlew build` — compile + run the full test suite.
- `./gradlew run` (`application` plugin, mainClass `scboardgame.server.ServerMain`) — start the server;
  optional port via `--args="<port>"`, `SCBG_PORT`, or the default 7070 (ch. 1 precedence). It prints
  each seat's bearer token and the admin token to stdout at startup (or honors `SCBG_ADMIN_TOKEN` if
  set — ch. 7).
- `docker compose up --build` (from `sc-boardgame/`, the parent directory — see below) — the
  containerized path: Postgres + the server, wired per `docker-compose.yml`. **Built and run for
  real**: Postgres reached healthy, the server started, connected, migrated, and served; a real
  40-command game was driven over HTTP and durably recorded (`game_entry`=40, `game_event`=67,
  matching exactly); a pinned `SCBG_GAME_ID` resumed the same game across a real `docker compose
  restart` (epoch 1→2, no duplicate rows); data survived `down && up`; the image runs as uid 10001,
  not root. See ch. 6's and ch. 9's persistence plan (`docs/implementation/persistence/plan.md`) for
  the full verification table.
- **BuildKit is a prerequisite for the container build, not an optional nicety.** The Compose file's
  build depends on `Dockerfile.dockerignore`, a BuildKit-only per-Dockerfile ignore-file convention
  (ch. 6's `.dockerignore`-placement correction) — the legacy pre-BuildKit builder does not read it
  at all and falls back to a context-root `.dockerignore`, which this repo's layout cannot even
  commit (`sc-boardgame/` is not a git repository any checkout here can write to). A "Docker is
  installed" machine is not guaranteed to have the `buildx`/`compose` CLI plugins either — on the
  machine this was verified against (Docker 29.6.2), neither shipped by default and both had to be
  installed by hand into `~/.docker/cli-plugins/` (no root needed). Confirm `docker buildx version`
  and `docker compose version` both succeed before trusting this build.

Requires a Java 24 JDK discoverable by Gradle's toolchain detection (auto-download is off in this
workspace).

See the [quickstart](../quickstart.md) for the end-to-end "spin up and drive a game" walkthrough.
