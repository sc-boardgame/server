# 6. Persistence & durability

> Package: `scboardgame.server.host` (`Journal`, `InMemoryJournal`, `DurableJournal`, `JournalFold`,
> `GameSnapshot`), `scboardgame.server.persistence` (`PersistenceConfig`, `Database`, `SqlErrors`,
> `PostgresJournal`, `GameRegistry`, `JournalFencedException`, `PersistenceException`,
> `CompletionRecorder`, `BuildInfo`), and `scboardgame.server.bootstrap` (`Bootstrap`,
> `AdminHandlers`).

The engine's own persistence is deferred (its `persistence` package is an empty placeholder), so the
server implements durability **externally**. There are now **three** `Journal` implementations —
in-memory, a local file, and PostgreSQL — behind the one unchanged `host.Journal` interface
(ch. 2). `SCBG_PERSISTENCE` (`memory` | `file` | `postgres`) selects one; **`memory` is the default**
and the pre-persistence behavior is byte-for-byte unchanged on that path (persistence/plan.md §6
decision 5, verified by `MemoryModeUnchangedTest`).

**Read this before trusting anything below.** This chapter documents the PostgreSQL backend in the
same declarative voice as the file backend it sits beside, and both now rest on comparable
evidence: every database-backed test **runs and passes** against a real `postgres:17-alpine`
Testcontainers instance (part of the full suite's 253 tests, 253 passed, 0 skipped, 0 failed as of
Iteration 5 — 190/190/0 at P3's original writing, the growth since is engine-catch-up codec
coverage, not new persistence work; ch. 10), and the container stack
(`Dockerfile`, `docker-compose.yml`) was built and driven end to end, including a real restart with
a pinned `SCBG_GAME_ID`. That closes most of the gap between "written correctly" and "proven," but
not all of it — see "The Critical defect found by review, and how it was closed" below for the one
property (append's definitiveness under a specific commit/ACK-loss/lease-revocation interleaving)
that a passing test suite does not, by itself, prove absent. See "Known limits" for the precise,
remaining scope of what is genuinely still open.

## The core principle: the journal is truth, seeded from three numbers

The durable source of truth is the **append-only command journal**, and its seed record is just
`{players, ruleset, seed}` — not a serialized game state. Because `GameState.newGame(players, ruleset,
seed)` is a deterministic pure factory and Setup is command-driven, the *entire* game — Setup shuffles
included — re-folds from `newGame(...)` + the recorded command log, with nothing baked in. This holds
identically for all three backends; `PostgresJournal` stores the same three values in the `game` row's
`players`/`ruleset`/`seed` columns.

This is strictly better than seeding from a serialized `GameState`, which would freeze a then-current
`serialVersionUID` and Setup's RNG outcomes into the durable record. A journal seeded from three
numbers survives an engine bug-fix: replay the commands through the *fixed* reducer and the corrected
history re-derives. **Do not "optimize" the seed back into a baked snapshot** — the code comments say
so for a reason, and `JournalFold`'s own drift check (below) is precisely what makes that survivable
in practice, not just in theory.

## Commands are truth; events are derived (the three-table hierarchy)

The PostgreSQL schema (`V1__initial_persistence.sql`) makes this hierarchy explicit as three tables,
and the rule holds in every phase: **on load, state is rebuilt only by folding commands.**

```
game          metadata + the re-foldable seed {players, ruleset, seed} + version stamps + epoch/status
  game_entry  the command log       — TRUTH    (state is only ever rebuilt from this)
  game_event  the emitted events    — DERIVED  (archival record of what actually happened)
```

- **`game`** — one row per game: `id` (uuid PK), `api_version`, `engine_version`/`server_version`
  (build-injected, see `BuildInfo` in ch. 9), `catalog_schema_version`, the seed columns
  (`players`/`ruleset` as `jsonb`, `seed` as `bigint`), `epoch` (the fencing lease, below), `status`
  (`PROVISIONING` | `ACTIVE` | `COMPLETED` | `ABANDONED`, `CHECK`-constrained), `last_seq`, and
  `created_at`/`started_at`/`ended_at` timestamps.
- **`game_entry`** — one row per committed `(command → events)` batch: `PRIMARY KEY (game_id,
  first_seq)`, `event_count`, `actor` (the leader name, from `CommandActor.actorOf`), `command`
  (`jsonb`, via `CommandCodec.encode`), `epoch` (the lease this batch was written under). The
  composite PK is simultaneously the idempotency key and the split-brain guard — see below.
  `CHECK (event_count > 0)` and `CHECK (first_seq > 0)` encode assumptions `GameHost` already makes.
- **`game_event`** — one row per emitted event: `PRIMARY KEY (game_id, seq)`, `entry_first_seq`
  (composite FK into `game_entry`), `event` (`jsonb`, via `OutboundJson.encode` on the **raw**
  `Event` — see ch. 3's redaction-boundary note: this table is written but never read back by this
  server). `ON DELETE CASCADE` from `game` through both child tables.

Events are stored because commands alone do not preserve a game against engine drift: the engine
reshapes its command/event set at nearly every milestone (four such changes have already happened —
`BattleStarted`/`BattleStubResolved` deleted at M8.2/M8.6, `BattleShortCircuited` at M8.6,
`BuildUnit` gaining a `destroys` field at M10.1, `MOBILIZE` requiring `PassMobilizeStep` at M7.1 —
with M11–M13 still ahead), each of which can make a journal written the week before unfoldable by
today's reducer. The stored `game_event` rows are the readable record of what actually happened even
when the commands alone can no longer be replayed.

## `Journal` interface (unchanged; one new marker)

```
append(long firstSeq, Command command, List<Event> events)
entriesFrom(long seq) -> List<Entry>          // Entry(firstSeq, command, events); feeds reconnect backfill (ch. 5)
size() -> int
seed() -> Seed                                 // Seed(PVector<PlayerId> players, Ruleset ruleset, long seed)
```

`append` **must be definitive** (persistence/plan.md §4 hurdle 2): it must never return or throw
leaving "did it commit?" unanswered. Either the batch is durable when this returns normally, or — if
it throws — the batch is *known* not to be durable, and the `firstSeq` run it was given is still
unclaimed. `GameHost` relies on exactly this to roll `nextSeq` back over a failed append (ch. 2). A
local `fsync` gives this for free (`DurableJournal`); a network round trip does not, which is why
`PostgresJournal.append` goes to the trouble of an explicit disambiguation query rather than guessing
at an update count (below).

`Journal.Fenced` is a bare marker interface, declared **here in `host`** and implemented by
`persistence.JournalFencedException`, purely so `GameHost` can classify a fencing failure without
`host` importing `persistence` — the same reason `onCommit` exists (ch. 2). `host` depending on
`persistence` would invert the package dependency the ArchUnit JDBC-confinement rule (ch. 9) relies
on.

## The shared fold — `JournalFold`

`DurableJournal.load` and `PostgresJournal.load` both need to rebuild a `GameState` from a seed plus a
recorded command log, and **two divergent fold implementations is the most dangerous outcome
available in this area** — a game written by one backend and replayed by the other would silently
rebuild a different state, undetected until a client saw an impossible board. `host.JournalFold` is
the one canonical replay loop, extracted so both backends share it verbatim:

```
JournalFold.Record(long firstSeq, int eventCount, Command command)
JournalFold.Result(GameState state, List<Journal.Entry> entries, long nextSeq)
JournalFold.fromScratch(Journal.Seed seed, List<Record> records, Engine engine) -> Result
```

Two properties, preserved from `DurableJournal`'s original loop and load-bearing for both backends:

- **Replay calls `engine.reduce` directly, never `GameHost.submit`.** Routing replay through the live
  pipeline would re-enter the single writer and re-append every replayed command to the journal being
  read, doubling history on every restart.
- **A command refused by the current reducer throws**, naming the offending `firstSeq` and the
  command — the signal that an engine change has made an archived journal unfoldable.
- **A command whose recorded `event_count` disagrees with what today's reducer emits also throws**
  (added alongside the extraction, persistence P2). This is the quieter half of engine drift and the
  one that does real damage if missed: left unchecked, the fold silently advances `seq` by the wrong
  amount, `GameHost`'s resumed `nextSeq` collides with an existing row, the next append lands on it
  via `ON CONFLICT`, and `PostgresJournal`'s disambiguation finds a *different* command at that seq —
  reporting "another writer owns this game" for what is actually engine drift, sending an operator
  hunting a split-brain that does not exist. The thrown message says so explicitly: *"This is engine
  drift, NOT a second writer."*

`DurableJournal` keeps its own `GameSnapshot` fold-*shortcut* locally (below); only the always-correct
from-scratch fold is shared. `DurableJournalTest` passes **unedited** after the extraction — the proof
the refactor was behavior-preserving.

## `DurableJournal` — the file format

An append-only **JSONL** file:

- **Line 1 — the header:** `{"apiVersion":1,"players":[…],"ruleset":{…},"seed":…}` — the re-foldable
  seed, never a serialized fixture.
- **Each subsequent line — one committed record:** `{"firstSeq":N,"eventCount":M,"command":{…via
  CommandCodec…}}`.

**Events are never stored in the file.** They are re-derived on load by replaying the command through
`Engine.reduce` (via `JournalFold`). `eventCount` is kept only so the snapshot fold-shortcut can locate
entry boundaries without running `reduce`. The in-memory entry list (with events) is still maintained,
so the reconnect backfill (ch. 5) works exactly as with `InMemoryJournal`.

`append` **`fsync`s** (`FileDescriptor.sync()`) before returning, so a crash loses nothing already
committed — the commit only reaches the caller once it's durable. This is what makes `append`
definitive for free on this backend.

## `PostgresJournal` — the database-backed journal (persistence P2)

Deliberately mirrors `DurableJournal`'s shape — `create`/`load`, and a `Loaded(state, journal,
nextSeq)` bundle — so `ServerMain` wires either backend the same way. Reads (`entriesFrom`, `size`)
are served from the same in-memory `Entry` list every backend keeps: SSE backfill never becomes a
database query per reconnect.

### `append` — one transaction, three statements

```sql
-- 1. the entry: idempotent AND epoch-fenced in one statement
INSERT INTO game_entry (game_id, first_seq, event_count, actor, command, epoch)
SELECT ?, ?, ?, ?, ?::jsonb, ?
WHERE EXISTS (SELECT 1 FROM game WHERE id = ? AND epoch = ?)
ON CONFLICT (game_id, first_seq) DO NOTHING;

-- 2. the events, batched (addBatch/executeBatch)
INSERT INTO game_event (game_id, seq, entry_first_seq, event) VALUES (…), (…), …
ON CONFLICT (game_id, seq) DO NOTHING;

-- 3. progress marker
UPDATE game SET last_seq = ? WHERE id = ? AND epoch = ?;
```

`seq = firstSeq + i` — assigned by `GameHost.fanOut` and threaded through unchanged, never
re-derived from a sequence or `max(seq)+1`: one `reduce` can emit a contiguous multi-event run, and
`first_seq` must be known *before* the insert for the insert to be idempotent at all. Encoding
(`CommandCodec.encode`, `OutboundJson.encode` per event, `CommandActor.actorOf(...).leader()`) happens
**once, on the writer thread, before the transaction**, so a retry compares against the exact bytes
the first attempt tried to write.

**Interpreting statement 1's update count — never guessed:**

| Result | Meaning | Action |
|---|---|---|
| 1 row | Committed. | Proceed to statements 2 and 3. |
| 0 rows | Ambiguous by construction: either the lease is gone, or a previous attempt already committed, or another writer owns this seq. | Disambiguate with one follow-up query comparing the *parsed* stored command (structural JSON equality, since `jsonb` normalizes key order) against ours, and the game's current epoch against ours. |

The disambiguation resolves to exactly one of: **success** (our own earlier attempt committed —
return without re-running statements 2/3, since all three share one transaction and there is nothing
to repair), **`JournalFencedException`** (a different command owns this seq, or our epoch lease was
revoked), or a loud `IllegalStateException` (a state the four-case table calls "should be
impossible"). Retrying is safe — and only safe — because this insert is idempotent; wrapping a
non-idempotent operation in `SqlErrors.withRetries` would double-append on the first network blip.

### The Critical defect found by review, and how it was closed

**This is the single most important fact about this backend**, because it is a hole in the exact
property ch. 2's `nextSeq` rollback depends on. An adversarial review round (commissioned specifically
because no SQL here could be executed) found that an earlier version of `append` could throw over a
batch that had **already durably committed**: container A commits `firstSeq = 5`, the transaction
lands at the server, and the acknowledgement is lost to a socket death; `SqlErrors` retries; meanwhile
a manager starts replacement container B, which acquires a new epoch. On A's retry, the entry insert's
`WHERE EXISTS (epoch = 1)` no longer matches (0 rows), the disambiguation query correctly finds A's
own command already stored (success) — but the *old* code then re-ran the progress-marker update
anyway, whose `WHERE epoch = 1` matched nothing, throwing a fencing exception over a batch that was
already permanently recorded. The consequence: the in-memory entry list silently lost a durable batch
(SSE backfill would skip it), `GameHost` rolled `nextSeq` back over a durable range (falsifying its
own rollback comment), and the player who made the move got a 409 for something in the permanent
record.

**The fix:** the "already committed" outcome now returns immediately, before statements 2 and 3 run at
all. The premise that they needed re-running to repair partial state was simply false — all three
share one transaction, so a durable entry implies durable events and a durable `last_seq`; there is
nothing to repair, and re-running them could only manufacture a failure. A container that is
durable-and-fenced learns it on its *next* append (no heartbeat needed — the check rides on work the
writer was doing anyway).

**This fix's regression tests now run against real PostgreSQL 17 and pass** (`PostgresJournalTest`
and the rest of the P2 suite — ch. 10):
`aRetryOfAnAlreadyCommittedBatchSucceedsEvenAfterTheLeaseWasRevoked` and
`theFencingStillSurfacesOnTheNextAppendAfterAnAlreadyCommittedRetry` both pass. **Read this
precisely, not as more than it is.** The scenario is a real commit that succeeds at the server while
its acknowledgement is lost to the client *and* a replacement container's lease revocation happens
in the window between — a three-way interleaving these tests reproduce by construction (they force
the "already committed, then epoch moved" state directly), not by racing real sockets and a real
manager against each other. A passing regression test is genuine evidence the fix behaves correctly
under the conditions it sets up; it is not proof that the underlying interleaving can never occur in
the field, because no ordinary test run reliably forces a real network partition to land in that
exact window. Treat `append`'s definitiveness as **fix verified under a constructed reproduction of
the failure mode, not proven impossible under every real-world interleaving** — the strongest claim
this evidence supports, and short of the strongest claim a reader might otherwise assume.

### Event-count and batch verification (also review findings, also closed)

Two further defects the same review found and this code now guards against:

- **The batched event insert's `executeBatch()` return value is checked, not discarded.** With `ON
  CONFLICT DO NOTHING`, an event that fails to land reports 0 rather than raising — undetected, this
  would let `append` report success while `game_entry.event_count` outran the events actually stored,
  and nothing downstream would ever notice (events are derived data, never folded on load). Every
  insert on the only reachable path must report exactly 1; a driver reporting
  `Statement.SUCCESS_NO_INFO` instead of per-row counts falls back to counting the rows that actually
  exist in the seq range, inside the same transaction.
- **The fold checks the stored `event_count`**, not just whether the reducer refuses — see
  `JournalFold` above.

Both are now exercised against a real driver: `JournalFold`'s two drift-check cases need no database
and always ran; `F2`'s `executeBatch()` counting is now also confirmed against a real PostgreSQL 17
connection via `EventPersistenceTest`/`AppendAtomicityTest`, which pass.

## Epoch fencing against split-brain

`game.epoch` is the fencing lease (persistence/plan.md §4 hurdle 3): bumped by `GameRegistry.acquire`
on every container start (including a restart), stamped on every `game_entry` row a container writes,
and checked in every `append`'s `WHERE` clause. A container fenced out by a second one discovers it on
its **next write**, with no heartbeat and no extra round trip — the check rides on work the writer was
already doing. `persistence.JournalFencedException` (implements `host.Journal.Fenced`) is thrown
non-retryably; `GameHost` surfaces it as `Unavailable(fenced = true)`, mapped to HTTP 409 (ch. 4), and
`ServerMain` logs at ERROR and begins shutdown on the first fenced result so an orchestrator reaps the
container.

## `GameRegistry` — the lease and lifecycle of the `game` row

```
GameRegistry.create(Journal.Seed seed, int catalogSchemaVersion, BuildInfo versions) -> UUID
GameRegistry.acquire(UUID gameId) -> Optional<Lease(gameId, epoch, seed)>
GameRegistry.statusOf(UUID gameId) -> Optional<String>     // diagnostic only, its own transaction
GameRegistry.complete(UUID gameId)                          // idempotent
```

- **`create`** writes a fresh `PROVISIONING` row — what a manager does before starting a container,
  or what a standalone container does for itself when `SCBG_GAME_ID` is absent. It does not acquire
  the lease; `acquire` is always called next, so both the manager-provisioned and standalone paths
  converge immediately.
- **`acquire`** is one statement: `epoch = epoch + 1`, `status` flips `PROVISIONING → ACTIVE` (a
  no-op if already `ACTIVE`), `started_at` set via `COALESCE` (so it survives every subsequent
  restart unchanged — the *first* start time, not the latest). **`WHERE status IN ('PROVISIONING',
  'ACTIVE')` is the load-bearing clause**: a `COMPLETED` or `ABANDONED` game matches nothing, zero
  rows come back, and the container **refuses to start** rather than appending past a finished
  game's final state. `statusOf` exists purely so that refusal can be reported with the game's actual
  status rather than a bare "could not acquire" — it runs in its own transaction, so it is a
  diagnostic-only read, not part of the decision.
- **`complete`** stamps `status = 'COMPLETED'`, `ended_at = COALESCE(ended_at, now())`, guarded by
  `WHERE status <> 'COMPLETED'` — idempotent so a container resumed onto an already-terminal game
  doesn't rewrite `ended_at` to the restart time.

Because in this deployment model **restart is the ordinary way a game continues** (ch. 1), nothing in
`GameRegistry` distinguishes "first start" from "restart" — it is the identical `acquire` call either
way.

## Completion detection — `CompletionRecorder`

Installed as a `GameHost.onCommit` listener (ch. 2) so it can live in `persistence` while `host` stays
free of any persistence import. On the first commit whose `GameStatus.of(state)` reaches
`Phase.GAME_OVER` (the engine's own `Frame.GameOverFrame` — the relay principle, ch. 1: nothing here
re-implements a win condition), it calls `registry.complete(gameId)`. Idempotent twice over: an
in-process `AtomicBoolean` stops it re-firing on every subsequent commit to an already-over game (which
still happens — a finished game keeps refusing commands, and refusals still commit nothing but do not
themselves trigger a listener call; the flag protects the case where further *accepted* commits somehow
occur), and `complete`'s own `WHERE status <> 'COMPLETED'` protects across a container restart. Also
checks the state the host was *constructed* with at `installOn` time, so a container resumed straight
onto an already-terminal game (which will never commit again — everything is refused) still records it
rather than waiting forever for a commit that can't come. A `PersistenceException` from `complete` is
swallowed and logged, not propagated: failing to *record* that a game ended must never make an
already-durable final move look like it failed to the player who made it.

## `SqlErrors` — retry classification

`SqlErrors.isRetryable(SQLException)` / `withRetries(String operation, Callable<T> work)` (3 attempts
total, deterministic 50 ms / 200 ms backoff, no jitter). Retryable: SQLState class `08*` (connection
exception), `40001`/`40P01` (serialization failure/deadlock — logged at WARN, since it should never
occur with one writer per game), `57P01` (admin shutdown/failover). Everything else — including
`23505` unique violation, which should be unreachable given `ON CONFLICT DO NOTHING` — is definitive,
no retry. Retries are safe here and nowhere else in the codebase specifically because
`PostgresJournal.append` is idempotent by construction; a non-idempotent operation retried this way
could silently double-execute a side effect.

**A real bug was found and fixed at the seam between P1 and P2**: `withRetries`'s catch-all used to
also catch *unchecked* exceptions, so `PostgresJournal.append`'s `JournalFencedException` (a
`RuntimeException`) was wrapped into a generic `IllegalStateException`, erasing the `Journal.Fenced`
marker `GameHost` classifies on — a fenced container would have been told "503, retry" instead of
"409, stop," retrying forever against a game it no longer owned. Fixed: `withRetries` now rethrows any
`RuntimeException` unchanged and never retries it. Both regression tests for this run without a
database and pass.

## `Database` — the pool and the migrate-or-validate decision

`Database.open(PersistenceConfig)` builds a HikariCP pool (`maximumPoolSize = 4`, `connectionTimeout =
3000 ms`) and applies session settings via `connectionInitSql` so they re-apply to every replacement
connection: `statement_timeout` (default 5000 ms — bounds a hung statement so it can't wedge the
single writer), `idle_in_transaction_session_timeout` (10 000 ms), `application_name =
scbg-game-<gameId>`. `synchronous_commit` is left at its Postgres default (`on`) — `GameHost.submit`
promises the caller durability before returning, and turning this off would silently convert that
promise into a lie. `SCBG_DB_MIGRATE=true` runs Flyway `migrate()`; `false` runs `validate()` and
**fails startup** on drift. Migration itself runs on a **separate, short-lived pool with
`statement_timeout` disabled** — a future migration slower than 5 s must not die with `57014` on a
timeout that exists to protect the game writer, not schema changes. `inTransaction` is the only place
`setAutoCommit(false)`/`commit`/`rollback` appear in the codebase; `PostgresJournal.append` builds
directly on it.

`PersistenceException` wraps every checked `SQLException` that would otherwise cross the
`persistence` package boundary — required because the ArchUnit JDBC-confinement rule (ch. 9) forbids
any class outside `persistence` from depending on `java.sql..`, and a `throws SQLException` signature
forces exactly that on its caller. `JournalFencedException` deliberately does not go through this
wrapper — callers must keep distinguishing it.

## Snapshots are a pure cache (file backend only)

`GameSnapshot` is a `record(long watermark, GameState state) implements Serializable`, written via
`ObjectOutputStream` + fsync and read back via an `Optional` (any read failure is a cache miss, never
a hard error). Because `GameState` is `Serializable`, a snapshot is a valid fold-shortcut: on load,
start from `snapshot.state()` and replay only the journal *tail* after `snapshot.watermark()`.

**But the journal always wins.** The snapshot shortcut is used only when its watermark aligns exactly
with a real entry boundary in the file; otherwise (absent, unreadable, or misaligned) the loader
silently falls back to a full fold from `newGame`. The invariant, enforced by a
deliberately-stale-snapshot test: *a snapshot can only ever save work, never change the answer, and
never fail the load.*

**`PostgresJournal` has no equivalent snapshot shortcut** — `load` always does a full from-scratch
fold over every `game_entry` row. The phase doc asked for a fold-timing measurement on a
multi-thousand-command game to decide whether one is warranted. **Measured: a 447-command,
447-entry journal folds cold in 23.7 ms** — comfortably under a second, and consistent with the
"no snapshot machinery warranted" conclusion at that scale. The plan's own 3000-command scenario
was not reachable: with the only catalog fixture that exists (`CatalogFixtures.m1Stub()`), every
seed tried reaches a conquest-point Normal Victory within roughly 250–500 commands, a property of
today's engine content rather than a measurement shortfall. **Do not read 23.7 ms at 447 commands as
covering the 3000-command case** — the fold is a linear replay over `engine.reduce`, so a
3000-command game is a real extrapolation, not a measured number, and remains open until a fixture
exists that reaches that length. See "Known limits."

## Provisioning — `Bootstrap` and the admin seam

`Bootstrap.twoPlayerBaseGame(long seed) → Provisioned(GameState state, Ruleset ruleset, long seed,
List<PlayerId> seats)` builds a fresh game via `newGame` with a hardcoded two-player base-game roster
(`player1`, `player2`; `new Ruleset(false, empty)`). This is the seam both `ServerMain` startup (in
every mode) and `POST /admin/bootstrap` drive.

`AdminHandlers` (admin-gated, ch. 7) exposes:

- **`POST /admin/bootstrap`** — the manager seam. Body `{players, ruleset, seed}` → `newGame`, mints
  seats, and returns them. Optionally `journalFile` (to persist to a file), or
  `resumeJournalFile`/`resumeSnapshotFile` (to fold an existing file-backed game). Hot-replaces the
  live game via `GameHostRegistry` (ch. 2) with no restart.
- **`POST /admin/snapshot`** — ops convenience for the file backend. Body `{"file":…}` → writes a
  `GameSnapshot`.

## `ServerMain`'s resume-or-provision path (P2 task 9)

```
MEMORY / FILE                     -> exactly the pre-persistence behavior, unchanged
POSTGRES + SCBG_GAME_ID present    -> registry.acquire(id) -> PostgresJournal.load -> GameHost from the folded state
POSTGRES + SCBG_GAME_ID absent     -> Bootstrap.twoPlayerBaseGame + registry.create + acquire -> PostgresJournal.create
```

Startup order is fixed and any failure aborts the whole startup rather than starting a server that
cannot persist: `Database.open → registry.acquire → journal load/create → GameHost → Javalin`. A
refused `acquire` (a `COMPLETED`/`ABANDONED`/nonexistent game) throws, naming the actual status —
refusing to start is the intended behavior, not a bug. On shutdown, the Javalin listener stops first,
then the `GameHost` writer closes (draining in-flight commands rather than aborting them — a command
whose caller is still waiting is committed, not lost), and only then is the pool closed; a SIGTERM'd
container leaves a clean `ACTIVE` row with a consistent `last_seq` for its replacement.

**`FILE` is not currently reachable from `ServerMain`.** `SCBG_PERSISTENCE=file` takes the identical
code path as `MEMORY` — `DurableJournal` is only ever constructed by a caller that builds a `GameHost`
directly (tests, or a future wiring), never by `ServerMain` itself. Read the mode table above as "file
mode exists and is fully tested at the `Journal` level, not yet wired into the process entry point,"
not as a claim that starting the server with `SCBG_PERSISTENCE=file` does anything different from
`memory` today.

## Restart recovery — file journal, proven

The durability proof is the journal-replay test: drive a game, record the journal, fold it from
`newGame` through `reduce`, and assert it reproduces the live `current` exactly. The restart-recovery
test goes further: provision → play → construct a *new* `GameHost` from the persisted file → assert the
rebuilt state equals the pre-restart state and the seq counter resumes correctly. This test **runs and
passes** — the file backend's restart-recovery claim is genuinely proven, not merely argued.

## Restart recovery — PostgreSQL, now proven two ways

The equivalent test (`ResumeAcrossRestartTest`: provision → play → close → new `ServerMain.start`
with the same `SCBG_GAME_ID` → assert identical `GameState`, correct next `seq`, epoch incremented by
exactly 1) **runs and passes**, against a real `postgres:17-alpine` container, alongside every other
database-backed test (`PostgresJournalTest`, `PostgresJournalIdempotencyTest`,
`PostgresJournalFencingTest`, `AppendAtomicityTest`, `EventPersistenceTest`, `EventSeqAlignmentTest`,
`GameRegistryLeaseTest`, `CompletionDetectionTest`, `GameHostConcurrencyTest[POSTGRES]`,
`MigrationTest`, `SchemaConstraintTest` — part of the full suite's 253 tests, 253 passed, 0
skipped, 0 failed as of Iteration 5 (190/190/0 at P3's original writing); ch. 10).

The story is proven a second, independent way, at the container level rather than the JUnit level:
a real `docker compose restart server` with `SCBG_GAME_ID` pinned resumed the same game — `epoch`
incremented 1 → 2, `game_entry` row count unchanged (no duplicates), and the folded `GameState`
identical (same phase, same current player) — after fixing a real bug found in that pass:
`docker-compose.yml` never forwarded `SCBG_GAME_ID` from `.env` into the container's environment at
all, so the documented resume workflow was dead on arrival until that one line was added (ch. 9,
plan.md §9 P3 row).

The Postgres restart-recovery story now rests on the same category of evidence the file journal's
does — a test that runs and passes, twice over, against a real backend — with one narrower caveat
still open: the append-definitiveness fix for the Critical defect found by review (above) is
verified under a constructed reproduction of its failure mode, not under a real, uncontrolled
commit/ACK-loss/lease-revocation race. That distinction is precise and worth keeping: restart
recovery in the ordinary case (a container dies cleanly or is killed, and a replacement starts) is
proven; the specific pathological interleaving F1 was about remains reasoned-and-tested-under-
simulation rather than observed occurring on its own.

## Relationship to the engine's future persistence

This deliberately mirrors what the engine will eventually do internally (its M11 persistence upgrade).
The server owning durability externally is correct for the first version; the two can converge later.

## Known limits

- **`append`'s definitiveness is verified against a constructed reproduction of its one known
  failure mode, not against a real, spontaneous occurrence of it.** The Critical F1 defect (a commit
  that could throw after already being durable, if its acknowledgement was lost and a lease revoked
  in the same window) was found by review and closed; its regression tests now run against real
  PostgreSQL 17 and pass. That is genuine evidence the fix works under the exact conditions those
  tests construct. It is not proof the three-way interleaving — a lost ACK racing a lease
  revocation — can never happen in the field, since no test suite reliably forces that race to occur
  on its own. Whoever changes `PostgresJournal.append` again should re-read the F1 writeup above
  before touching the disambiguation logic.
- **The fold-timing measurement is taken, but only at a scale short of the plan's target.**
  Measured: a 447-command, 447-entry journal folds cold in 23.7 ms. The plan's 3000-command scenario
  was not reached — every seed tried against the only catalog fixture that exists
  (`CatalogFixtures.m1Stub()`) reaches a conquest-point Normal Victory within roughly 250–500
  commands, a property of current engine content, not of the measurement. Whether `PostgresJournal`
  needs a snapshot shortcut at genuinely multi-thousand-command scale remains open — see "Snapshots
  are a pure cache" above — though 23.7 ms at 447 commands gives no reason to expect a problem
  before M11–M13 add enough content for games to run longer.
- **`FILE` mode is not wired into `ServerMain`** — see above. It is fully implemented and tested at
  the `Journal`/`GameHost` level, just not reachable via `SCBG_PERSISTENCE=file` today.
- **The in-memory entry list is never trimmed** (all three backends), so the reconnect backfill scan
  and memory grow with game length. Fine for one game; a seq-indexed lookup and a trimming policy
  (with a snapshot behind it) are the natural follow-ups.
- **The retention window (ch. 5) is a policy knob on top of the journal, not a durability boundary**,
  for any backend.
- **`GameRegistry.acquire`-then-`statusOf` is a two-query race** whose value is diagnostic only and
  never drives a decision — `acquire` itself is the atomic, load-bearing check.
