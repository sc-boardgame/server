# P1 — Schema, config, DB plumbing

> Phase 1 of the [persistence plan](../plan.md). Depends on S6 (the existing `Journal` seam).
> No runtime behavior change.

## Goal

Land the dependency set, the `persistence` package and the architectural rule that keeps JDBC
inside it, the schema as one Flyway migration, the connection pool, config, version stamps, and the
Testcontainers harness. When P1 is done, `./gradlew build` is green, every existing test passes
unchanged, and the server still runs with no database.

## Depends on / unblocks

- **Depends on:** S6 (`Journal`, `DurableJournal`, `Bootstrap`).
- **Unblocks:** P2 (everything), P3 (the config surface the container passes in).

## Engine surface touched

None at runtime. `CATALOG_SCHEMA_VERSION` is read once at startup for the `game` row stamp.

---

## Tasks

### 1. `build.gradle.kts` — dependencies

```kotlin
// Persistence (docs/implementation/persistence/plan.md). All JDBC use is confined to
// scboardgame.server.persistence, enforced by ArchitectureTest.
implementation("org.postgresql:postgresql:42.7.7")
implementation("com.zaxxer:HikariCP:5.1.0")
implementation("org.flywaydb:flyway-core:10.20.1")
runtimeOnly("org.flywaydb:flyway-database-postgresql:10.20.1")

testImplementation("org.testcontainers:postgresql:1.20.4")
testImplementation("org.testcontainers:junit-jupiter:1.20.4")
```

- Flyway 10 splits the Postgres dialect into `flyway-database-postgresql`; without it,
  `Flyway.configure()` fails at runtime with "no database plugin". This is the most common Flyway-10
  setup mistake.
- Hikari and Flyway both log through SLF4J; `slf4j-simple` is already a `runtimeOnly` dependency,
  so no new logging wiring is needed. Expect Flyway to be chatty at INFO on first run.
- Verify all four resolve under the pinned **Java 24** toolchain before writing code
  (`./gradlew dependencies --configuration runtimeClasspath`). If a version does not support 24,
  bump it and record the correction in the "As implemented" note.

### 2. `persistence/package-info.java`

Create `src/main/java/scboardgame/server/persistence/` with a package-info stating the rule: this
is the only package in the server permitted to touch JDBC. Everything else goes through `Journal`
or the small types defined here.

### 3. `ArchitectureTest` — allow-list additions and the JDBC confinement rule

Three additions to the existing facade-ban allow-list (`java..` already covers `java.sql`, but
`javax.sql.DataSource` needs its own entry):

```java
"javax.sql..",
"org.postgresql..",
"com.zaxxer.hikari..",
"org.flywaydb..",
```

Then the load-bearing part — a second rule in the same spirit as the facade ban:

```java
@ArchTest
static final ArchRule jdbcIsConfinedToThePersistencePackage =
    noClasses().that().resideOutsideOfPackage("scboardgame.server.persistence..")
        .should().dependOnClassesThat().resideInAnyPackage(
            "java.sql..", "javax.sql..", "org.postgresql..", "com.zaxxer.hikari..", "org.flywaydb..")
        .because("all JDBC use is confined to scboardgame.server.persistence "
               + "(persistence/plan.md §6 decision 6) — no handler, host, or codec class "
               + "ever touches a Connection");
```

**Prove the ban bites**, following the existing `theAlarmBitesWhenAVariantIsDropped` discipline:
temporarily add `import java.sql.Connection;` to a class in `host/`, confirm the rule fails, remove
it. Record that you did this in the "As implemented" note.

### 4. `src/main/resources/db/migration/V1__initial_persistence.sql`

The DDL from [`../plan.md §7`](../plan.md#7-schema), verbatim — all three tables and the index.

`src/main/resources/` does not exist yet; create it. Confirm the migration lands in the built
artifact: `./gradlew jar && unzip -l build/libs/*.jar | grep migration`.

### 5. `persistence/PersistenceConfig.java`

A record read from the environment, with the defaults from
[`../plan.md §8`](../plan.md#8-configuration):

```java
public record PersistenceConfig(
        Mode mode, String url, String user, String password,
        Optional<UUID> gameId, boolean migrate, int statementTimeoutMs) {

    public enum Mode { MEMORY, FILE, POSTGRES }

    public static PersistenceConfig fromEnvironment();
    public static PersistenceConfig fromMap(Map<String, String> env);   // test seam
}
```

- **`MEMORY` is the default** when `SCBG_PERSISTENCE` is unset. This is an exit criterion.
- `POSTGRES` with a missing `SCBG_DB_URL` fails fast at startup with a message naming the missing
  variable — never a `NullPointerException` three layers down.
- `fromMap` exists because a JVM cannot portably mutate its own process environment, and config
  tests need to vary it.
- Override `toString()` to redact `password`. A record's generated `toString` prints every
  component, and this one will end up in a startup log line.

### 6. `persistence/Database.java`

Owns the pool and the migration decision. Nothing else in the server constructs a `DataSource`.

```java
public final class Database implements AutoCloseable {
    public static Database open(PersistenceConfig config);   // pool + migrate-or-validate
    public DataSource dataSource();
    public <T> T inTransaction(SqlFunction<T> work);          // begin/commit/rollback, one place
    public void close();
}
```

Apply these settings — the defaults are wrong for a writer that blocks an HTTP response:

| Setting | Value | Why |
|---|---|---|
| `synchronous_commit` | **`on`** (leave default) | `GameHost.submit` promises the caller the command is durable before returning. Setting this to `off` silently converts that contract into a lie. |
| `statement_timeout` | `5000` ms | A hung statement otherwise wedges the single writer thread, and with it the whole game. |
| `idle_in_transaction_session_timeout` | `10000` ms | Backstop against a leaked transaction pinning a connection. |
| `application_name` | `scbg-game-<gameId>` | Makes `pg_stat_activity` legible when a game misbehaves. |
| Hikari `maximumPoolSize` | `4` | One writer plus occasional reads. |
| Hikari `connectionTimeout` | `3000` ms | Bounded, and shorter than `statement_timeout`. |
| JDBC `socketTimeout` | `10` s | Guard against a silently dead TCP connection. |
| JDBC `tcpKeepAlive` | `true` | Detect a dead peer across a container restart. |

Set the session-level ones via Hikari's `connectionInitSql` or `dataSourceProperties` so they apply
to every pooled connection including replacements.

`migrate` per `SCBG_DB_MIGRATE`: `true` → `Flyway.migrate()`; `false` → `Flyway.validate()` and
**fail startup** on a validation error.

`inTransaction` is the only place `setAutoCommit(false)`/`commit`/`rollback` appear — P2's append is
a multi-statement transaction and builds directly on it.

### 7. `persistence/SqlErrors.java` — retry classification

```java
public static boolean isRetryable(SQLException e);
public static <T> T withRetries(String operation, Callable<T> work);  // 3x, 50/200/500ms backoff
```

| SQLState class | Examples | Policy |
|---|---|---|
| `08*` connection exception | `08006`, `08003` | Retry up to 3×. |
| `40001` / `40P01` serialization / deadlock | | Retry up to 3×. Should not occur with a single writer, so **log at WARN**. |
| `57P01` admin shutdown | failover | Retry up to 3×. |
| `23505` unique violation | | Never reachable (`ON CONFLICT DO NOTHING`). Fail loudly if seen. |
| everything else | constraint, syntax, auth | Definitive failure; no retry. |

Keep the backoff deterministic (no jitter) so tests are reproducible. Log every retry at WARN with
the operation name and the `SQLState` — a silent retry is an invisible outage.

Retries are **only** safe because P2's append is idempotent; cross-reference that in the javadoc.

### 8. Build-injected version stamps

`game.engine_version` and `game.server_version` tell a future reader which build produced an
archived game. They come from the build, not a hand-edited constant.

In `build.gradle.kts`, generate a properties resource at build time:

```kotlin
val generateBuildInfo by tasks.registering {
    // writes build/generated/resources/scboardgame-build.properties with
    //   server.version=<git -C . describe --always --dirty>
    //   engine.version=<git -C <engineDir> describe --always --dirty>
    // Falls back to "unknown" when git is unavailable.
    // Declare inputs/outputs so the task is cacheable and does not force a rebuild every run.
}
sourceSets.main { output.dir(generateBuildInfo.map { /* the generated dir */ }) }
```

`persistence/BuildInfo.java` reads it from the classpath with `"unknown"` fallbacks, so an image
built from a tarball with no `.git` still starts. Resolve the values at **build** time — the
container has no repo, so a runtime `git` call cannot work.

### 9. `PostgresTestBase` (test scope)

A shared Testcontainers base under `src/test/java/scboardgame/server/persistence/`:

- **One singleton container for the whole suite**, not `@Container` per class. Postgres costs 2–5 s
  to start; per-class containers make the suite unbearable. Use the static-field + `start()` +
  no-`stop()` pattern (Ryuk reaps it at JVM exit).
- Gate with `Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable())` so the
  suite **skips** rather than fails on a machine without Docker. CI has Docker.
- Per-test isolation by truncation, not re-migration:
  `TRUNCATE game RESTART IDENTITY CASCADE` in `@BeforeEach` (cascades to both child tables).
- A `Database` factory pointed at the container with `migrate = true`.

---

## Tests to write

| Test | Asserts |
|---|---|
| `PersistenceConfigTest` | Default mode is `MEMORY` with an empty environment; `POSTGRES` without `SCBG_DB_URL` fails fast with a message naming the variable; `toString()` does not contain the password. |
| `MigrationTest` | `migrate` on an empty database succeeds; all three tables and the index exist; running `migrate` twice is a no-op; `validate` passes afterwards. |
| `SchemaConstraintTest` | `game_entry` with `event_count = 0` is rejected; a duplicate `(game_id, first_seq)` is rejected; an invalid `status` is rejected; `DELETE FROM game` cascades to `game_entry` and `game_event`. |
| `SqlErrorsTest` | `08006` and `40001` classify retryable; `23505` and `42601` do not; `withRetries` gives up after 3 attempts and rethrows the original. |
| `ArchitectureTest` (extended) | The JDBC confinement rule holds and is proven to bite; the allow-list additions do not accidentally re-open `engine.reduce..`. |
| `BuildInfoTest` | Returns non-blank values, or exactly `"unknown"` — never null. |

**Regression gate:** `./gradlew build` with no `SCBG_*` variables set runs the entire existing suite
green, and `ServerMain.start(0, seed)` still works with no database reachable. Assert this
explicitly.

## Exit checklist

- [x] Postgres JDBC, Hikari, Flyway (+ the Postgres dialect module) and Testcontainers resolve on Java 24.
- [x] `scboardgame.server.persistence` exists; the ArchUnit JDBC rule is in place and proven to bite.
- [x] `V1__initial_persistence.sql` creates all three tables and is present in the built artifact.
- [x] `Database.open` pools, applies every setting in task 6, and honors `SCBG_DB_MIGRATE` — **now exercised against a real Postgres 17** (see "Real execution" below; originally implemented and unit-inspected only).
- [x] `PersistenceConfig` defaults to `MEMORY`; `POSTGRES` misconfiguration fails fast; the password never prints.
- [x] `BuildInfo` returns build-injected versions with a safe fallback and no runtime `git` call.
- [x] The Testcontainers harness uses one shared container and skips without Docker.
- [x] No runtime behavior changed; the full pre-existing suite is green with no database.

## Notes

`Database.inTransaction` has no caller in P1. It lands here anyway because P2's append is a
multi-statement transaction, and letting each call site manage its own `setAutoCommit` is how
connection-leak bugs get written.

---

## As implemented (P1 — shipped)

> **Update: Docker later became available on this machine (see `9c018bc` / P2's "Real execution"
> note) and `MigrationTest`/`SchemaConstraintTest` now run against a real PostgreSQL 17 and pass.**
> The paragraphs below describe the original, Docker-less implementation pass and are kept for
> history; treat "Real execution — Docker now available" further down this note as authoritative
> for current status.

**Result:** `./gradlew clean build` is green: **115 tests total, 109 passed, 6 skipped, 0 failed**
(up from the 82 pre-existing tests measured on this same machine before P1 — the plan's stated
baseline of 78 could not be reproduced verbatim here, but every pre-existing test still passes
unedited; the delta is entirely new P1 tests). The 6 skipped are exactly the two Testcontainers-
backed classes (`MigrationTest`, `SchemaConstraintTest`) — see "Unverified" below, and "Real
execution" further down for how that changed. `./gradlew jar`
was also run standalone and confirmed both `db/migration/V1__initial_persistence.sql` and
`scboardgame-build.properties` land in `build/libs/sc-board-game-server.jar`.

### What shipped

- `build.gradle.kts`: the four pinned persistence dependencies (task 1) plus `org.slf4j:slf4j-api`
  (see correction below), the `generateBuildInfo` task (task 8), and its `sourceSets.main.output`
  wiring.
- `src/main/java/scboardgame/server/persistence/`: `package-info.java`, `PersistenceConfig.java`,
  `Database.java`, `SqlErrors.java`, `BuildInfo.java`.
- `src/main/resources/db/migration/V1__initial_persistence.sql` — the schema from plan.md §7,
  copied **verbatim**, character-for-character, no changes.
- `src/test/java/scboardgame/server/ArchitectureTest.java` — extended with the four/five
  allow-list additions (task 3), the `jdbcIsConfinedToThePersistencePackage` rule, and an automated
  bite-proof test (`theJdbcConfinementRuleBitesWhenAnOutsideClassImportsSql`) built the same way
  `CodecContractTest.theAlarmBitesWhenAVariantIsDropped` proves the codec drift alarm — against a
  small in-memory `JavaClasses` fixture, not a real source-file mutation left in the tree.
- New tests: `PersistenceConfigTest`, `SqlErrorsTest`, `BuildInfoTest`, `MigrationTest`,
  `SchemaConstraintTest`, `PostgresTestBase` (harness, no tests of its own), plus
  `NoDatabaseRegressionTest` (top-level, not in the P1 test table by name, but implements the
  phase's explicit regression-gate instruction: "assert this explicitly" that `ServerMain.start`
  still works with no `SCBG_*` variables and no database reachable).

### Corrections found against real dependency versions (task 1)

**None needed a version bump at the time.** All four pinned coordinates from plan.md task 1 —
`org.postgresql:postgresql:42.7.7`, `com.zaxxer:HikariCP:5.1.0`, `org.flywaydb:flyway-core:10.20.1`
+ `org.flywaydb:flyway-database-postgresql:10.20.1`, and
`org.testcontainers:postgresql`/`junit-jupiter:1.20.4` — resolved cleanly against the Java 24
toolchain (`./gradlew dependencies --configuration runtimeClasspath` /
`--configuration testRuntimeClasspath`, verified before writing any code) and compiled/ran without
issue. The plan's warning about Flyway 10 needing the separate `-database-postgresql` dialect
module in a `runtimeOnly` block turned out to be exactly correct and necessary — it *is* required.
**Later correction:** once Docker became available, `org.testcontainers:postgresql`/`junit-jupiter`
needed bumping **1.20.4 → 1.21.4** — not because 1.20.4 failed to resolve, but because its
docker-java could not negotiate Docker 29's API version at all (see P2's "Real execution" note and
commit `9c018bc`). The four non-Testcontainers coordinates needed no change.

**One addition the plan didn't call out:** `SqlErrors`' "log every retry at WARN" requirement
(task 7) needs `org.slf4j.Logger`/`LoggerFactory` on the **compile** classpath, not just the
runtime classpath. `slf4j-api` was already present transitively at compile time (Javalin/Jetty pull
it in), so the build technically compiled without an explicit dependency — but relying on an
incidental transitive leak for a class that references it directly is fragile (a Javalin upgrade
could silently drop it), so `implementation("org.slf4j:slf4j-api:2.0.17")` was added explicitly.
Consequence: `org.slf4j..` also had to be added to `ArchitectureTest`'s facade-ban allow-list
(alongside the four JDBC-adjacent entries task 3 specifies) — without it, the facade-ban rule
itself rejects `persistence/` for depending on a "library the server hasn't declared."

**Build script gotcha (not a dependency-version issue, but worth recording):** inside
`build.gradle.kts`, the top-level `java { toolchain { ... } }` block shadows the `java` package
root as an unqualified identifier — `java.util.Properties()` / `java.io.ByteArrayOutputStream()`
fail to resolve ("Unresolved reference: util"/"io") because Kotlin resolves the bare name `java`
against the script's own `java` extension accessor before ever considering it a package prefix.
Fixed with explicit `import java.util.Properties` at the top of the file instead of qualifying
inline. Anyone adding more `java.*` usage to this build script needs the same import, not a
qualified reference.

**Also switched away from the deprecated `Project.exec` API**: an initial `project.exec { ... }`
implementation for `git describe` compiled but printed a Gradle-8-line deprecation warning; rewrote
`gitDescribe` in terms of `providers.exec { ... }` (the current, configuration-cache-friendly
process-execution API) instead.

### ArchUnit bite-proof (task 3) — both forms performed

1. **Automated, permanent regression test** — `ArchitectureTest.theJdbcConfinementRuleBitesWhenAnOutsideClassImportsSql()`:
   builds an in-memory `JavaClasses` fixture (a private nested `BadFixture` class with a
   `java.sql.Connection` field) and asserts the confinement rule reports it by name. Passes.
2. **One-time manual proof against a real source file**, as instructed: temporarily added
   `import java.sql.Connection;` plus a `private Connection biteProofField;` field to
   `src/main/java/scboardgame/server/host/GameHostRegistry.java` (a bare unused import alone
   produces no bytecode reference for ArchUnit to see — it had to be an actual field/usage), then
   ran `./gradlew test --tests "scboardgame.server.ArchitectureTest"`. **Exact failure observed:**

   ```
   Architecture Violation [Priority: MEDIUM] - Rule 'no classes that reside outside of package
   'scboardgame.server.persistence..' should depend on classes that reside in any package
   ['java.sql..', 'javax.sql..', 'org.postgresql..', 'com.zaxxer.hikari..', 'org.flywaydb..'],
   because all JDBC use is confined to scboardgame.server.persistence (persistence/plan.md §6
   decision 6) — no handler, host, or codec class ever touches a Connection' was violated (1 times):
   Field <scboardgame.server.host.GameHostRegistry.biteProofField> has type <java.sql.Connection>
   in (GameHostRegistry.java:0)
   ```

   The other two `ArchitectureTest` cases (`serverMainSourcesOnlyDependOnTheEngineFacadeAndAllowedLibraries`,
   `theJdbcConfinementRuleBitesWhenAnOutsideClassImportsSql`) still passed at the same time —
   confirming the failure was specific to the injected violation, not a broken rule. The import and
   field were then removed; `git diff` against `GameHostRegistry.java` afterward showed **no
   changes** (confirmed clean revert), and the full `ArchitectureTest` class was re-run green.

### Design decisions / ambiguities resolved

- **`SqlErrors.withRetries` attempt count vs. task 7's "3x, 50/200/500ms backoff" comment.** The
  P1 "Tests to write" table states plainly: "`withRetries` gives up after 3 attempts." Read
  literally, that fixes the **total** call count at 3 — which only needs two inter-attempt backoff
  gaps (50ms before attempt 2, 200ms before attempt 3). The third backoff value (500ms) from task
  7's pseudocomment is defined in the `BACKOFFS_MS` array for fidelity with that comment but is
  never reached at the current `MAX_ATTEMPTS = 3` — documented explicitly in `SqlErrors`' javadoc
  so a future reader isn't puzzled by dead-looking array capacity. If P2 or later phases want a 4th
  attempt, raising `MAX_ATTEMPTS` makes that value live with no other change.
- **`Database.inTransaction`/`SqlErrors.withRetries` both declare `throws SQLException`** (checked,
  not wrapped) — deliberate, so the "rethrows the original" test requirement is literal (`assertSame`,
  not just `instanceof`), and so P2's `PostgresJournal.append` can compose them directly:
  `SqlErrors.withRetries("append", () -> db.inTransaction(conn -> { ... }))`.
- **`BuildInfo`'s test seam takes a `ClassLoader`, not a `Class<?>`.** An earlier draft took an
  anchor `Class<?>` and called `anchor.getResourceAsStream(RESOURCE_NAME)`, but `RESOURCE_NAME`
  necessarily starts with `/` (the resource lives at the classpath root, not next to `BuildInfo`'s
  own package) — and `Class#getResourceAsStream` with a leading `/` is *always* absolute regardless
  of which class it's called on, so the "missing resource" test case could never actually exercise
  the fallback (it kept finding the real generated file). Switched to
  `ClassLoader#getResourceAsStream` (root-relative already, no leading `/` needed) with an isolated
  `new URLClassLoader(new URL[0], null)` in the test to reliably get a true miss.
- **`PostgresTestBase` gives `MigrationTest` its own per-test database inside the shared container**
  (`freshDatabaseConfig`, a plain `CREATE DATABASE` against the container's admin connection — not
  a second container) rather than routing it through the one `sharedDatabase()` every other DB test
  reuses. `MigrationTest` needs to observe Flyway migrating from a genuinely empty schema and
  running `migrate` twice as a no-op; sharing a database that `SchemaConstraintTest` (or a future
  test) has already migrated and populated would make "empty database" untestable and risk one
  class's schema state leaking into another's, given JUnit doesn't guarantee test-class execution
  order.

### UNVERIFIED — no Docker on this machine (original finding; see "Real execution" below)

**This machine has no `docker` or `podman` binary at all**, confirmed before writing any test code.
`PostgresTestBase.gateOnDockerAvailability()` (a static `@BeforeAll` on the shared base, guaranteed
to run before any container is touched — the field backing the singleton container is never even
constructed if the assumption fails) calls `Assumptions.assumeTrue(DockerClientFactory.instance()
.isDockerAvailable())`, wrapped in a `try/catch (Throwable)` so a probing failure can never surface
as anything but a skip. Confirmed empirically: `./gradlew clean build` reports `MigrationTest`'s 2
tests and `SchemaConstraintTest`'s 4 tests as **SKIPPED**, completes in ~7–8 seconds with no
multi-minute hang, and every non-DB test (`PersistenceConfigTest`, `SqlErrorsTest`, `BuildInfoTest`,
`ArchitectureTest`, `NoDatabaseRegressionTest`, and the entire pre-existing suite) runs and passes
for real.

**Consequently, the following are UNVERIFIED against a real PostgreSQL and remain P1's open risk
for whoever next runs this with Docker available:**
- That `Database.open` actually applies every session/pool setting in task 6's table against a
  live server (the connection-init SQL string was checked for syntactic plausibility only, never
  executed against real Postgres).
- `MigrationTest`'s three assertions (fresh migrate succeeds, migrate-twice is a no-op, validate
  passes afterward) — the SQL and Flyway wiring look correct by inspection, but Flyway's exact
  behavior (particularly around `cleanDisabled` defaults, which needed no override here since
  nothing calls `clean()`) has not been exercised.
- `SchemaConstraintTest`'s four constraint assertions (`event_count > 0`, the composite PK, the
  status `CHECK`, and cascade delete) — the DDL is copied verbatim from a reviewed spec, but the
  exact Postgres `SQLState` values asserted (`23514` for both check violations, `23505` for the
  PK) have not been confirmed against a live server, only against pgjdbc's documented SQLSTATE
  table.
- `PostgresTestBase`'s container lifecycle itself (image pull, startup timing, the shared-container
  reuse across classes, the `freshDatabaseConfig`/`CREATE DATABASE` isolation strategy for
  `MigrationTest`) has never actually started a container.

**Whoever picks up P2 should run this phase's DB-backed tests first, on a machine with Docker,
before building on top of `Database`/`PersistenceConfig`/the schema** — this note exists precisely
so that gap isn't silently forgotten.

### Real execution — Docker now available

Docker later became available on this machine (see P2's "Real execution" note and commit
`9c018bc`, which bumped Testcontainers 1.20.4 → 1.21.4 after Docker 29 rejected 1.20.4's API
negotiation outright). `MigrationTest` and `SchemaConstraintTest` now run for real against a
`postgres:17-alpine` Testcontainers instance and pass, as part of the full suite's **190 tests, 190
passed, 0 skipped, 0 failed**. Each item the previous section flagged as open is resolved:

- `Database.open`'s session/pool settings (task 6) are confirmed applied against a live server —
  the connection-init SQL runs without error and the tests that depend on a working pool
  (everything DB-backed) pass.
- `MigrationTest`'s three assertions (fresh migrate succeeds, migrate-twice is a no-op, validate
  passes afterward) all pass against real Flyway 10.20.1 running its migration on real PostgreSQL
  17.
- `SchemaConstraintTest`'s four constraint assertions (`event_count > 0`, the composite PK, the
  status `CHECK`, cascade delete) all pass, confirming the predicted `23514`/`23505` SQLStates were
  right.
- `PostgresTestBase`'s container lifecycle (image pull, shared-container reuse across classes, the
  `freshDatabaseConfig` isolation strategy for `MigrationTest`) works as designed — confirmed
  running, not merely inspected.

No defect was found in any of this phase's own code during real execution — the corrections needed
were entirely at the harness/tooling layer (Testcontainers version, the availability-gate logging),
recorded in P2's "Real execution" note since that is where the fix landed.

### What P2 needs to know

- `Database.inTransaction` and `SqlErrors.withRetries` are both implemented and unit-tested
  (`SqlErrorsTest`) but have **no caller yet** — exactly as the phase doc's "Notes" section says to
  expect. Their signatures (`inTransaction(SqlFunction<T>) throws SQLException`,
  `withRetries(String, Callable<T>) throws SQLException`, rethrowing the original exception
  unwrapped) are stable and ready for `PostgresJournal.append` to compose directly.
- `ServerMain` was **not touched at all** in P1 — verified by grep, and implicitly by
  `ArchitectureTest` importing and checking all of `scboardgame.server..` including `ServerMain`.
  P2 task 9 is the first phase that wires persistence into it.
- `PersistenceConfig.gameId()` is already `Optional<UUID>`-typed and parses `SCBG_GAME_ID` today,
  ready for P2's resume-or-provision branch — nothing more to add there.
- The Testcontainers harness (`PostgresTestBase`) is ready to extend for P2's much larger DB-backed
  test list (`PostgresJournalTest`, `GameRegistryLeaseTest`, etc.) — reuse `sharedDatabase()`/
  `truncateSharedTables()` for anything that just needs a migrated schema; only reach for
  `freshDatabaseConfig` if a test specifically needs to drive Flyway itself from empty.
