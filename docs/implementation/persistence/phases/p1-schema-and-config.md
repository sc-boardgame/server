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

- [ ] Postgres JDBC, Hikari, Flyway (+ the Postgres dialect module) and Testcontainers resolve on Java 24.
- [ ] `scboardgame.server.persistence` exists; the ArchUnit JDBC rule is in place and proven to bite.
- [ ] `V1__initial_persistence.sql` creates all three tables and is present in the built artifact.
- [ ] `Database.open` pools, applies every setting in task 6, and honors `SCBG_DB_MIGRATE`.
- [ ] `PersistenceConfig` defaults to `MEMORY`; `POSTGRES` misconfiguration fails fast; the password never prints.
- [ ] `BuildInfo` returns build-injected versions with a safe fallback and no runtime `git` call.
- [ ] The Testcontainers harness uses one shared container and skips without Docker.
- [ ] No runtime behavior changed; the full pre-existing suite is green with no database.

## Notes

`Database.inTransaction` has no caller in P1. It lands here anyway because P2's append is a
multi-statement transaction, and letting each call site manage its own `setAutoCommit` is how
connection-leak bugs get written.

---

## As implemented (P1 — not started)

_Record here when the phase closes: what shipped, every correction found against the real database
or the real dependency versions, and anything the plan got wrong._
