# 10. Testing

The server mirrors the engine's layered, evidence-driven testing ethos: each load-bearing decision has
a test that would fail loudly if it broke. Tests are grouped by the concern they defend.

## Architecture / drift guards

- **`ArchitectureTest`** (ArchUnit) — the facade ban (ch. 8), an allow-list of engine public packages,
  **plus (persistence P1) `jdbcIsConfinedToThePersistencePackage`** (ch. 9): no class outside
  `scboardgame.server.persistence` may depend on `java.sql..`/`javax.sql..`/`org.postgresql..`/
  `com.zaxxer.hikari..`/`org.flywaydb..`. Both rules are proven to bite: the facade ban on an illegal
  `engine.reduce..` import, the JDBC rule on an in-memory `JavaClasses` fixture
  (`theJdbcConfinementRuleBitesWhenAnOutsideClassImportsSql`) and, once during implementation, on a
  real temporary `java.sql.Connection` field added to `host.GameHostRegistry` and reverted afterward.
- **`CodecContractTest`** — the drift alarm (ch. 3, 8). Reflects `getPermittedSubclasses()` over
  `Command`/`RedactedEvent`/`Rejection`, **and (persistence P2) raw `Event`**, and asserts the codec
  covers every variant; a permanent `theAlarmBitesWhenAVariantIsDropped` test locks the
  `Command`/`RedactedEvent`/`Rejection` coverage logic, and `theRawEventAlarmBitesWhenAVariantCarriesAnUnserializableShape`
  locks the raw-`Event` shape-walk. This is the test that fired when engine M8 combat landed; the raw
  `Event` arm shipped *before* `PostgresJournal` existed and found no gap.
- **`EngineLinkageSmokeTest`** — constructs `EngineImpl(CatalogFixtures.m1Stub())`, proving the engine
  resolves on the classpath.

## Codec round-trips

- **`CommandCodecRoundTripTest`** — `Command → JSON → Command` equals the original for every variant,
  including the composite-id and payload-heavy ones (`MoveUnit`, `TransportUnit`, `PlaceZAxisRoute`,
  `PurchaseBuildingOrModule` with its payment map, and the combat commands).
- **`IdCodecTest`** — per-id-type round-trips, especially the composite ids (`OrderId`, `RouteEndpoint`,
  both `ResourceCardId` variants) and any combat id shapes.
- **`OutboundStabilityTest`** — serializes real `RedactedEvent`s harvested by driving a game, plus a
  `PlayerView` and representative `Rejection`s; asserts schema-valid, `@kind`-tagged JSON with `RuleId`
  present on rejections.
- Strictness cases — malformed / unknown-`@type` / missing / extra / wrong-scalar / unparseable-id →
  `DecodeError`, never a partial command.
- **`CatalogJsonTest`** — the catalog output parses and carries `schemaVersion`.

## Pipeline & concurrency (`host/`)

- **`GameHostWalkingSkeletonTest`** — drives `newGame` → Setup → a full no-combat round entirely through
  `submit`, picking each command from `legalCommands`; asserts the engine's accept/offer invariant and
  that the flow ends where expected. (A `GameDriver` test helper encapsulates the generic drive loop.)
- **`GameHostConcurrencyTest`** — N threads submit concurrently; asserts the journal's seqs form one
  gap-free total order, no event lost/duplicated, and folding the journal reproduces `current`.
- **`GameHostReadConsistencyTest`** — interleaves reads with concurrent writes; asserts a read never
  observes a torn/partial state.
- **`GameHostRefusalTest`** — an illegal command returns the typed `Rejection` and leaves `current`,
  `nextSeq`, and the journal untouched.
- **`GameHostSeqRollbackTest`** (persistence P2) — with a `Journal` test double that throws on the
  *k*-th `append`: the failed batch's seq range is **reused** by the next successful command (no
  permanent gap), and `current`/the watermark are unchanged by the failure. Genuinely proven to be
  needed, not just written: the try/catch it exercises was temporarily deleted from
  `GameHost.applyOnWriter` during implementation and this test caught it (two of its four cases
  failed with the exact gap it exists to prevent), then restored and re-verified green. Needs no
  database, so it runs on every build.
- **`GameHostViewWatermarkTest`** — hammers reads vs. writes and asserts the returned `(view,
  watermark)` always equals folding the journal to exactly the returned watermark (the atomic-read
  invariant, ch. 2), plus per-seat hand redaction.
- **`BootstrapTest`**, **`InMemoryJournalTest`** — the provisioning seam and the journal contract.

## HTTP, observe & reconnect

- **`HttpServerTest`** — the headline end-to-end drive: with two seat tokens, over HTTP only
  (`java.net.http.HttpClient`), create a game and drive it from `newGame` through Setup and a full round
  via `GET /api/legal-commands` + `POST /api/commands`. Plus authz (403/401), malformed (400), refusal
  (422 + `RuleId`), and the read endpoints.
- **`CommandActorTest`** — `actorOf` extracts the right player from a command's `player` component.
- **`SseChannelTest`** — divergence (two seats, genuinely owner-only content), ordering (each event once
  in `seq` order), no-leak, and slow-consumer drop (the healthy subscriber keeps receiving while the
  slow one is dropped, without stalling the writer).
- **`ViewHandlerTest`** — `GET /api/view` over real HTTP: 401s, watermark consistency, per-seat divergent
  redaction.
- **`SseReconnectTest`** — exact `Last-Event-ID` catch-up (including a command racing the reconnect
  handshake), and the past-window re-bootstrap → `GET /api/view` → resume-from-watermark round trip.

## Durability — file backend (runs everywhere)

- **`DurableJournalTest`** — the durability proof: fold a recorded journal from `newGame` through
  `reduce` and assert it reproduces `current`; restart recovery (rebuild a `GameHost` from the file,
  assert equal state + resumed seq); and the journal-tail-wins property (a deliberately stale snapshot
  still yields the fully-current state). **Passes unedited** after the `JournalFold` extraction
  (persistence P2 task 2) — the proof that pulling the shared replay loop out of `DurableJournal` was
  behavior-preserving.
- **`AdminHandlersTest`** — `POST /admin/bootstrap` provisions a fresh game (returns seats) that the
  command flow accepts; the admin gate rejects a missing/wrong `X-Admin-Token`; `POST /admin/snapshot`
  works.
- **`JournalFoldTest`** — the shared fold matches pre-extraction `DurableJournal` behavior; a command
  refused by the current reducer throws naming the `firstSeq`; **and (persistence P2's review round)
  a recorded `event_count` disagreeing with what today's reducer emits throws too**, naming both
  counts and stating explicitly that this is engine drift, not a second writer (ch. 6). Needs no
  database — genuinely runs.
- **`ServerMainConfigResolutionTest`** (persistence P3) — `SCBG_PORT`/`SCBG_ADMIN_TOKEN` precedence
  against `args`, blank-vs-absent handling, and that two token mints differ. Exercises
  `ServerMain.resolvePort`/`resolveAdminToken` directly (pure functions over their inputs), so it
  needs no environment mutation and genuinely runs.

## Bug reporting (`bugreport/`)

Nothing in this group can create an issue in a real repository. `FakeGitHub` is a
`com.sun.net.httpserver.HttpServer` on an ephemeral loopback port, and
`SC_BUGREPORT_GITHUB_API_BASE_URL` is what points the client at it — the seam exists for exactly this
reason, because "it only ran once" is not a property a test suite has.

- **`BugReportConfigTest`** — `fromMap` enabled/disabled, every repo spelling (`owner/repo`, the
  browser URL, `.git`, a clone line), each variable missing *and* blank, a malformed repo failing
  fast while naming the variable, and `toString` redacting the token.
- **`IssueAssemblerTest`** — title derivation; a freetext containing a fence unable to close its own
  block (asserted positionally: the forged heading must sit *between* the opening and closing
  fences); the full state present and labelled apart from the reporting player's redacted view; the
  unredacted-state warning opening the body; truncation of the state and both logs with every drop
  **announced with exact counts**; the user's own words surviving a truncation intact; the stated
  priority order (state > journal > client log) holding when all three are oversized.
- **`BugReportEndpointTest`** — the documented contract over real HTTP against a real `ServerMain`:
  `201` (asserting the issue carries the *server's* journal, after playing a real command), **the
  full-unredacted-state proof** (drives Setup until both seats exist, then asserts the issue carries
  the real `Rng` — which every seat's `PlayerView` zeroes, asserted first as a precondition, so this
  cannot pass against a redacted dump — plus the other player's own record and every raw `Event`
  verbatim), `400`
  (empty/over-long text, malformed body, wrongly-typed `eventLog`, oversized body), `429`, `502`
  (upstream rejection, unreachable host, a `201` with no issue number) and `503` when unconfigured.
- **`TokenNeverLeaksTest`** — the one that matters. Drives the full path against a stub that echoes
  the `Authorization` header back in its error body — the case real GitHub would never produce and a
  naive "include the upstream response" implementation leaks a PAT through — and asserts the token is
  absent from every response body, from the filed issue (including when a user pastes it into the
  freetext or a client smuggles it through `client`/`eventLog`), and from captured `System.out`/
  `System.err`. Each case also asserts the *redaction marker* is present, so it cannot pass
  vacuously against a server that simply logged nothing.
- **`RateLimitTest`** — window arithmetic against a hand-moved clock: per-client and global caps,
  rollover, and that repeated refusals do not push the window forward.

## Durability — PostgreSQL backend (Testcontainers; genuinely run against PostgreSQL 17)

`PostgresTestBase` (`src/test/java/scboardgame/server/persistence/`) is the shared harness every
DB-backed test extends:

- **Gated with `Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable())`**, in a
  static `@BeforeAll` that runs before any container field is even constructed — a machine without
  Docker sees these tests reported as **skipped**, never failed and never hung on a socket that will
  never answer. **The gate also now recovers and logs the underlying failure at WARN** rather than
  swallowing it — Docker 29 rejects Testcontainers 1.20.4's docker-java handshake outright (it
  negotiates API 1.32; Docker 29 requires ≥1.40), and the old gate caught `Throwable` and returned
  `false` unconditionally, so "Docker present but broken" was indistinguishable from "no Docker at
  all" and surfaced as a bare `SKIPPED` with no clue why. Bumping to **Testcontainers 1.21.4** (which
  tries 1.44 and falls back to 1.32) fixed the underlying negotiation; the logging fix means a future
  regression like this one is diagnosable from plain `./gradlew test` output instead of looking
  identical to a Docker-less machine.
- **One singleton `PostgreSQLContainer` for the whole suite**, not one per test class — a static
  field, lazily started, never explicitly stopped (Testcontainers' Ryuk reaper tears it down at JVM
  exit). Postgres costs 2–5 s to start; per-class containers would make the suite unbearable.
  Pinned to `postgres:17-alpine` — matching `docker-compose.yml`'s image, so the DB-backed suite is a
  meaningful gate on what actually gets deployed (an earlier mismatch against `postgres:16-alpine`
  was caught and fixed during implementation; ch. 6, ch. 9 have the Flyway-compatibility reasoning).
- **Per-test isolation by truncation** (`TRUNCATE game RESTART IDENTITY CASCADE`, cascading to both
  child tables) rather than re-migrating, except `MigrationTest`, which needs a genuinely empty
  schema and gets its own sibling database inside the same container (`freshDatabaseConfig`, a plain
  `CREATE DATABASE`) so it doesn't disturb the schema every other DB test shares.

**The test classes themselves** (`PostgresJournalTest`, `PostgresJournalIdempotencyTest`,
`PostgresJournalFencingTest`, `AppendAtomicityTest`, `EventPersistenceTest`,
`EventSeqAlignmentTest`, `GameRegistryLeaseTest`, `CompletionDetectionTest`,
`ResumeAcrossRestartTest`, `MigrationTest`, `SchemaConstraintTest`, and the `[POSTGRES]` parameter of
`GameHostConcurrencyTest`) mirror the file backend's proofs one for one — round-trip fidelity,
restart recovery, idempotent/fenced `append`, transaction atomicity, stored-event/seq alignment, the
lease state machine, completion detection, and the concurrent-total-order property. `PostgresJournalEncodingTest`
(seed encode/decode, JSON structural-equality) is deliberately split out from the DB-backed classes so
it runs everywhere without a container.

**Every one of the classes in the previous paragraph now runs and passes**, against a real
`postgres:17-alpine` Testcontainers instance — confirmed on a restarted Gradle daemon (Testcontainers
caches its Docker-availability check per daemon, so a stale negative from before the 1.21.4 bump
would otherwise survive), with the container independently confirmed running mid-suite. See ch. 6's
"Known limits" for the one thing a passing suite does not settle: `append`'s definitiveness under
the specific commit/ACK-loss/lease-revocation interleaving behind the Critical F1 defect is verified
under a constructed reproduction of that state, not under a real, spontaneous race — a distinction
worth keeping precisely, not blurring into either "unproven" or "proven impossible."

## Running the suite

`./gradlew build` runs everything: **256 tests, 256 passed, 0 skipped, 0 failed** as of engine
`e16f7ae`'s gap-fix catch-up (253/253/0/0 at Iteration 5's M10.2–M11.6 catch-up; 190/190/0/0 at
persistence P3's original writing; the latest growth is three `CommandCodecRoundTripTest`
additions pinning the renamed `PlacePlanet.Attachment.existingPlanetPrintedSide` wire key — the
17-command registry extension, the `IdCodec` PVector/PSet fix, the `RevealOrder` re-shape all
predate it — not new persistence work), including every
database-backed class in the section above, against real PostgreSQL 17. Concurrency- and
timing-sensitive tests (the `GameHost*`, SSE, and file-durability suites) were each re-run several
times during development to rule out flakiness. HTTP/SSE tests bind an ephemeral port (`start(0,
…)`) and use the JDK `HttpClient`, so no external services are needed for anything outside the
Postgres suite. **A green `./gradlew build` is now evidence the Postgres backend's SQL executes
correctly against a real server** — every `INSERT`/`UPDATE`/`SELECT` in `PostgresJournal` and
`GameRegistry`, the Flyway migration, and the schema constraints have all run for real and passed on
first execution. It is not evidence that every reasoned-through failure mode (F1 above) has been
forced to occur and survived; that remains a narrower, explicitly named exception (ch. 6).

## What is deliberately *not* tested here

Game-rule correctness — that is the engine's job, covered exhaustively by its own suite. The server's
tests assert *transport* correctness: ordering, redaction pass-through, wire round-trips, resumption,
and durability. Where a test needs to know "what is public," it reuses the engine's own
`EventRedactorTest`/`PlayerViewTest` expectations rather than re-deriving them.
