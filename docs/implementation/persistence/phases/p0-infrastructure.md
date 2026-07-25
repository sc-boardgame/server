# P0 — Infrastructure, config, migrations

> Phase 0 of the [persistence plan](../plan.md). Depends on S6 (the existing `Journal` seam).
> **Deliberately no behavior change.**

## Goal

Land everything the later phases need — the dependency set, the `persistence` package and the
architectural ban that keeps JDBC inside it, the complete schema as one Flyway migration, the
Testcontainers harness, and build-injected version stamps — **without changing a single runtime
code path**. When P0 is done, `./gradlew build` is green, every existing test passes unchanged,
and the server still runs with no database anywhere in sight.

This phase exists because the schema is the one thing P1/P2/P3 all depend on. Getting it wrong is
far cheaper to discover here than three phases later.

## Depends on / unblocks

- **Depends on:** S6 (`Journal`, `DurableJournal`, `GameSnapshot`, `Bootstrap`).
- **Unblocks:** P1 (everything), and the parallel P2/P3 split (both rely on the full DDL existing).

## Engine surface touched

**None at runtime.** `CatalogJson.toJson` is called once at startup to compute `catalog_hash`;
that is the only engine call this phase adds, and it is an existing passthrough.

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

Notes for whoever runs this:
- Flyway 10 splits the Postgres dialect into `flyway-database-postgresql`; without it,
  `Flyway.configure()` fails at runtime with "no database plugin". This is the single most common
  Flyway-10 setup mistake — do not omit it.
- Hikari and Flyway both log through SLF4J; `slf4j-simple` is already a `runtimeOnly` dependency,
  so no new logging wiring is needed. Expect Flyway to be chatty at INFO on first run.
- Verify all four resolve under the pinned **Java 24** toolchain before writing any code
  (`./gradlew dependencies --configuration runtimeClasspath`). If a version does not support 24,
  bump it and record the correction in the "As implemented" note rather than downgrading the
  toolchain.

### 2. `src/main/java/scboardgame/server/persistence/package-info.java` — the new package

Create the package with a package-info that states the rule: **this is the only package in the
server permitted to touch JDBC.** Everything else goes through `Journal` or the small types
defined here.

### 3. `ArchitectureTest` — two new rules

The existing facade-ban allow-list needs three additions (Hikari, Flyway, and the JDBC API — note
`java..` already covers `java.sql`, but `javax.sql.DataSource` needs its own entry):

```java
"javax.sql..",
"org.postgresql..",
"com.zaxxer.hikari..",
"org.flywaydb..",
```

Then add a **second, new rule** in the same spirit as the facade ban — this is the load-bearing
part of the task, not the allow-list edit:

```java
@ArchTest
static final ArchRule jdbcIsConfinedToThePersistencePackage =
    noClasses().that().resideOutsideOfPackage("scboardgame.server.persistence..")
        .should().dependOnClassesThat().resideInAnyPackage(
            "java.sql..", "javax.sql..", "org.postgresql..", "com.zaxxer.hikari..", "org.flywaydb..")
        .because("all JDBC use is confined to scboardgame.server.persistence "
               + "(persistence/plan.md §6 decision 7) — no handler, host, or codec class "
               + "ever touches a Connection");
```

**Prove the ban bites.** Following the existing `theAlarmBitesWhenAVariantIsDropped` discipline,
temporarily add `import java.sql.Connection;` to a class in `host/`, confirm the rule fails, then
remove it. Record in the "As implemented" note that you did this.

### 4. `src/main/resources/db/migration/V1__initial_persistence.sql`

The complete DDL from [`../schema.md §2`](../schema.md#2-ddl--v1__initial_persistencesql), verbatim
— **all four tables**, including the `game_event` table and the `epoch`/`status`/`last_seq` columns
that only P2/P3 write. Do not split it across migrations.

`src/main/resources/` does not exist yet; create it. Confirm Gradle picks it up (it is on the
default `main` resources path, but verify the migration is actually in the built jar —
`./gradlew jar && unzip -l build/libs/*.jar | grep migration`).

Migrations are **append-only**. Once `V1` has been applied anywhere, never edit it; add `V2`.

### 5. `persistence/PersistenceConfig.java`

A record read from the environment, with the defaults from
[`../schema.md §7`](../schema.md#7-environment-configuration):

```java
public record PersistenceConfig(
        Mode mode, String url, String user, String password,
        Optional<UUID> gameId, boolean migrate, int statementTimeoutMs) {

    public enum Mode { MEMORY, FILE, POSTGRES }

    public static PersistenceConfig fromEnvironment() { … }
}
```

Requirements:
- **`MEMORY` is the default** when `SCBG_PERSISTENCE` is unset. This is an exit criterion.
- `POSTGRES` with a missing `SCBG_DB_URL` fails fast at startup with a clear message naming the
  variable — never a `NullPointerException` three layers down.
- Provide a test-friendly `fromMap(Map<String,String>)` so config tests do not mutate the real
  process environment (which is not portable to change in-JVM).
- Never log or echo `password`. Give the record a custom `toString()` that redacts it — a record's
  generated `toString` prints every component, and this one will end up in a startup log line.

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

- Apply every Hikari and JDBC setting from [`../schema.md §5`](../schema.md#5-connection-and-session-settings).
  Set `statement_timeout` and `application_name` via Hikari's `connectionInitSql` or
  `dataSourceProperties`, so they apply to every pooled connection including replacements.
- `migrate` per `SCBG_DB_MIGRATE`: `true` → `Flyway.migrate()`; `false` → `Flyway.validate()`,
  and **fail startup** on a validation error. Game containers run with `false`
  ([plan.md hurdle 8](../plan.md#4-hurdles-and-which-phase-clears-each)).
- `inTransaction` is the only place `setAutoCommit(false)`/`commit`/`rollback` appear. P1 and P2
  both build on it; do not let transaction management spread.

### 7. `persistence/SqlErrors.java`

The retry-classification table from [`../schema.md §6`](../schema.md#6-retry-policy), as code:

```java
public static boolean isRetryable(SQLException e);   // by SQLState class
public static <T> T withRetries(String operation, Callable<T> work);  // 3×, 50/200/500ms backoff
```

Keep the backoff deterministic (no jitter) so tests are reproducible. Log every retry at WARN with
the operation name and the `SQLState` — a silent retry is an invisible outage.

### 8. Build-injected version stamps

`game.engine_version` and `game.server_version` are the columns that tell a future reader whether
re-folding an archived game is even meaningful ([plan.md §2](../plan.md#2-why-this-is-more-than-a-driver-swap-replay--re-derivation)).
They must come from the build, not a hand-edited constant that will rot.

In `build.gradle.kts`, generate a properties resource at build time:

```kotlin
val gitDescribe: (File) -> String = { dir -> /* `git -C <dir> describe --always --dirty`,
                                                falling back to "unknown" if git is unavailable */ }

val generateBuildInfo by tasks.registering {
    // writes build/generated/resources/scboardgame-build.properties with
    //   server.version=<describe of ./>
    //   engine.version=<describe of ../rulesEngine>
    // Declare inputs/outputs so the task is cacheable and does not force a rebuild every run.
}
sourceSets.main { output.dir(generateBuildInfo.map { … }) }
```

Then `persistence/BuildInfo.java` reads it from the classpath, with `"unknown"` fallbacks so a
build without git (a container image built from a tarball) still starts.

> Do not shell out to `git` at *runtime*. The container will not have the repo.

### 9. `persistence/CatalogRef.java`

```java
public record CatalogRef(String hash, int schemaVersion, JsonNode json) {
    public static CatalogRef of(Catalog catalog);        // CatalogJson.toJson + SHA-256 of UTF-8 bytes
    public void ensureStored(Database db);               // INSERT … ON CONFLICT (hash) DO NOTHING
}
```

Per-game catalogs are [out of scope](../plan.md#5-explicitly-out-of-scope); this is the seam only.
Today every game references the one built-in catalog.

### 10. `PostgresTestBase` (test scope)

A shared Testcontainers base under `src/test/java/scboardgame/server/persistence/`:

- **One singleton container for the whole suite**, not `@Container` per class. Starting Postgres
  costs 2–5 s; per-class containers will make the suite unbearable. Use the static-field +
  `start()` + no-`stop()` pattern (Ryuk reaps it at JVM exit).
- `@EnabledIfSystemProperty` (or an equivalent `Assumptions.assumeTrue`) gate so the suite still
  runs on a machine with no Docker — it should **skip**, not fail. CI sets the property.
- Per-test isolation by **truncation**, not by re-migrating:
  `TRUNCATE game, catalog_ref RESTART IDENTITY CASCADE` in a `@BeforeEach`.
- A `Database` factory pointed at the container with `migrate = true`.

---

## Tests to write

| Test | Asserts |
|---|---|
| `PersistenceConfigTest` | Default mode is `MEMORY` with an empty environment; `POSTGRES` without `SCBG_DB_URL` fails fast with a message naming the variable; `toString()` does not contain the password. |
| `MigrationTest` (Testcontainers) | `Flyway.migrate()` on an empty database succeeds; all four tables exist with the expected columns; running `migrate` twice is a no-op; `validate` passes afterwards. |
| `SchemaConstraintTest` (Testcontainers) | `game_entry` with `event_count = 0` is **rejected**; a duplicate `(game_id, first_seq)` is rejected; an invalid `status` is rejected; `DELETE FROM game` cascades to `game_entry`/`game_event`/`game_snapshot`. |
| `CatalogRefTest` | `CatalogRef.of` is deterministic — the same catalog hashes identically across two calls **and across two JVMs** (run one hash in a forked JVM, or assert against a checked-in golden hash). `ensureStored` twice inserts one row. |
| `SqlErrorsTest` | `08006` and `40001` classify retryable; `23505` and `42601` do not; `withRetries` gives up after 3 attempts and rethrows the original. |
| `ArchitectureTest` (extended) | The JDBC ban holds; the allow-list additions do not accidentally re-open `engine.reduce..`. |
| `BuildInfoTest` | Returns non-blank values, or exactly `"unknown"` — never null. |

**Regression gate for the whole phase:** `./gradlew build` with no `SCBG_*` variables set must run
the entire existing suite green, and `ServerMain.start(0, seed)` must still work with no database
reachable. Assert this explicitly rather than assuming it.

## Exit checklist

- [ ] Postgres JDBC, Hikari, Flyway (+ the Postgres dialect module) and Testcontainers resolve on Java 24.
- [ ] `scboardgame.server.persistence` exists; the ArchUnit JDBC ban is in place and **proven to bite**.
- [ ] `V1__initial_persistence.sql` creates all four tables and is present in the built jar.
- [ ] `Database.open` pools, applies every setting from schema.md §5, and honors `SCBG_DB_MIGRATE`.
- [ ] `PersistenceConfig` defaults to `MEMORY`; `POSTGRES` misconfiguration fails fast; the password never prints.
- [ ] `BuildInfo` returns build-injected versions with a safe fallback and no runtime `git` call.
- [ ] `CatalogRef.of` is proven deterministic across JVMs.
- [ ] The Testcontainers harness uses one shared container and **skips** without Docker.
- [ ] **No runtime behavior changed.** The full pre-existing suite is green with no database.

## Notes

- The temptation to "just add the tables we need now" is real, and wrong. The full DDL in P0 is
  what lets P2 and P3 proceed in parallel without a shared file, and it means no migration in this
  plan ever `ALTER`s a table the plan itself created.
- `Database.inTransaction` looks like over-abstraction for P0, which has no callers. It is not:
  P1's append and P2's append-with-events are both multi-statement transactions, and letting each
  manage its own `setAutoCommit` is how connection-leak bugs get written.

---

## As implemented (P0 — not started)

_Record here when the phase closes: what shipped, every correction found against the real database
or the real dependency versions, and anything the plan got wrong._
