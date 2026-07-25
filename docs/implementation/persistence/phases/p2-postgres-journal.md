# P2 — `PostgresJournal`

> Phase 2 of the [persistence plan](../plan.md). Depends on P1.
> The load-bearing phase: this is where games actually get saved.

## Goal

Back the existing `Journal` interface with PostgreSQL — commands and their events written
transactionally on every commit — and harden `GameHost`'s writer for a commit path that can now
genuinely fail. When P2 is done, a container can be killed mid-game and a replacement pointed at
the same `game_id` rebuilds an identical `GameState` and resumes the `seq` counter correctly,
proven against a real database.

## Depends on / unblocks

- **Depends on:** P1 (`Database`, `PersistenceConfig`, `SqlErrors`, the schema, `BuildInfo`).
- **Unblocks:** P3 (the container needs something to persist to).

## Engine surface touched

`GameState.newGame(players, ruleset, seed)` and `Engine.reduce` for the fold — the same two calls
`DurableJournal.fullFold` already makes. `Event.getPermittedSubclasses()` for the extended contract
test. `GameStatus.of(GameState)` for completion detection. No new engine calls.

---

## Tasks

### 1. Extend the drift alarm to raw `Event` — do this first

`CodecContractTest` reflects `Command`, `RedactedEvent` and `Rejection` and asserts `OutboundJson`
can serialize every permitted subtype. It does **not** cover `Event` (verified against the test
source). P2 makes `OutboundJson` serialize raw `Event`s on the hot path, so a variant carrying an id
shape `IdCodec` does not know would become a mid-game write failure rather than a build failure.

Add to `CodecContractTest`, reusing the existing recursive shape check:

```java
@Test
void outboundJsonCanSerializeEveryRawEventVariant() {
    // Same reflection + recursive component walk the RedactedEvent case already does,
    // over Event.getPermittedSubclasses(). A gap fails the build naming the variant.
}
```

Ship this before task 3. If the alarm finds a variant `OutboundJson` cannot handle, that is a codec
fix that must land before any event is written.

> Expected outcome: it passes immediately — the outbound serializer is generic over record
> components and `RedactedEvent` already exercises the same machinery. If it does not, the finding
> belongs in the "As implemented" note.

### 2. `host/JournalFold.java` — extract the fold once

`DurableJournal.fullFold` and `tryShortcut` contain the canonical replay loop, and
`PostgresJournal` needs exactly the same logic. Extract it — two divergent fold implementations is
the most dangerous outcome of this phase.

```java
public final class JournalFold {

    public record Record(long firstSeq, int eventCount, Command command) {}

    public record Result(GameState state, List<Journal.Entry> entries, long nextSeq) {}

    /** Folds from newGame(seed) through every record, in order, via engine.reduce. */
    public static Result fromScratch(Journal.Seed seed, List<Record> records, Engine engine);
}
```

Placed in `host/`, not `persistence/`: `persistence` already depends on `host` for `Journal`, and
putting the shared fold in `persistence` would invert that into a cycle.

Preserve verbatim the properties `DurableJournal` documents and its tests assert:
- Replay calls `engine.reduce` **directly, never `GameHost.submit`** — this is what prevents
  double-append (S6 Hazard A).
- A refused command during replay throws with the offending `firstSeq` and the command named.

`DurableJournal` keeps its snapshot shortcut (`tryShortcut`) locally; only the from-scratch fold is
shared. Then rewrite `DurableJournal` to delegate, and **`DurableJournalTest` must pass unedited** —
that is the proof the extraction was behavior-preserving. If a test needs editing, the extraction is
wrong.

### 3. `persistence/PostgresJournal.java` — the core

```java
public final class PostgresJournal implements Journal {

    public record Loaded(GameState current, PostgresJournal journal, long nextSeq) {}

    /** Fresh game: writes the `game` row and returns an empty journal. */
    public static PostgresJournal create(Database db, UUID gameId, Journal.Seed seed,
                                         int catalogSchemaVersion, int epoch);

    /** Resume: reads the seed from `game`, folds every `game_entry` row, returns the rebuilt state. */
    public static Loaded load(Database db, UUID gameId, Engine engine, int epoch);

    @Override public Seed seed();
    @Override public void append(long firstSeq, Command command, List<Event> events);
    @Override public List<Entry> entriesFrom(long seq);
    @Override public int size();
}
```

Deliberately mirrors `DurableJournal`'s shape — `create`/`load`/`Loaded(state, journal, nextSeq)` —
so `ServerMain` wires it the same way.

**`append` — the method that must be exactly right.** One transaction via `Database.inTransaction`:

```sql
-- 1. the entry: idempotent (hurdle 2) and epoch-fenced (hurdle 3) in one statement
INSERT INTO game_entry (game_id, first_seq, event_count, actor, command, epoch)
SELECT :game_id, :first_seq, :event_count, :actor, :command::jsonb, :epoch
WHERE EXISTS (SELECT 1 FROM game WHERE id = :game_id AND epoch = :epoch)
ON CONFLICT (game_id, first_seq) DO NOTHING;

-- 2. the events, batched
INSERT INTO game_event (game_id, seq, entry_first_seq, event) VALUES (…), (…), …
ON CONFLICT (game_id, seq) DO NOTHING;

-- 3. progress marker
UPDATE game SET last_seq = :last_seq WHERE id = :game_id AND epoch = :epoch;
```

Interpreting statement 1's update count — **never guess**:

- **1 row** — committed. Proceed to statements 2 and 3.
- **0 rows** — ambiguous by construction. Disambiguate with one follow-up query:

```sql
SELECT e.command, g.epoch AS current_epoch
FROM game g LEFT JOIN game_entry e ON e.game_id = g.id AND e.first_seq = :first_seq
WHERE g.id = :game_id;
```

| Result | Meaning | Action |
|---|---|---|
| `command` equals our own encoded command | A previous attempt did commit (ambiguous network failure) | **Success.** Return normally. |
| `command` is a *different* command | Another writer owns this seq | Throw `JournalFencedException`. Do not retry. |
| `command` is null and `current_epoch != :epoch` | Our lease was revoked | Throw `JournalFencedException`. |
| `command` is null and `current_epoch = :epoch` | Should be impossible | Throw `IllegalStateException` — fail loudly. |

Further requirements:

- **Encode on the writer thread**: `CommandCodec.encode(command)`,
  `OutboundJson.encode(event)` per event, `CommandActor.actorOf(command).leader()` for `actor`.
  (`CommandActor` already exists in `auth/` and reflects the `player` record component — **the
  `Journal` interface does not need to change to carry the actor.**) Encoding here keeps the
  committed bytes identical to what the retry path compares against.
- **`seq = firstSeq + i`**, matching exactly what `GameHost.fanOut` assigns. Do not re-derive it
  independently; an off-by-one here silently desynchronizes the archive from the live feed.
- **Batch the event inserts** (`addBatch`/`executeBatch` or a multi-row `VALUES`). A cascade can
  emit a dozen events; a dozen round trips per command is the difference between a 2 ms and a 30 ms
  commit.
- Wrap the whole transaction in `SqlErrors.withRetries`. Retrying is safe precisely because
  statement 1 is idempotent.
- Only after a definitive commit, add the `Entry` to the in-memory list.

`entriesFrom`/`size` are served from the in-memory list, exactly as `DurableJournal` does — SSE
backfill is unchanged.

### 4. `persistence/JournalFencedException.java`

```java
/** This container's epoch lease was revoked, or another writer owns a seq we tried to claim.
    Fatal and non-retryable: two containers are live for one game. */
public final class JournalFencedException extends RuntimeException {}
```

A distinct type because the handling differs: a retryable I/O failure rejects one command; a fencing
failure means this process must stop serving the game.

### 5. `persistence/GameRegistry.java` — the `game` row

```java
public final class GameRegistry {
    /** Create a PROVISIONING row. Used by the manager, and by standalone provisioning. */
    public UUID create(Journal.Seed seed, int catalogSchemaVersion, BuildInfo versions);

    /** Container startup: bump epoch, PROVISIONING -> ACTIVE, stamp started_at.
        Empty if the game is COMPLETED/ABANDONED or absent. */
    public Optional<Lease> acquire(UUID gameId);

    /** Terminal: stamp status/ended_at. Idempotent. */
    public void complete(UUID gameId);

    public record Lease(UUID gameId, int epoch, Journal.Seed seed) {}
}
```

`acquire` runs:

```sql
UPDATE game
SET epoch = epoch + 1,
    status = CASE WHEN status = 'PROVISIONING' THEN 'ACTIVE' ELSE status END,
    started_at = COALESCE(started_at, now())
WHERE id = :game_id AND status IN ('PROVISIONING', 'ACTIVE')
RETURNING epoch;
```

**Zero rows means refuse to start** — a container must never append past a `COMPLETED` game's final
state. Fail startup with a message naming the game's actual status.

The returned `epoch` is threaded into `PostgresJournal`, stamped on every `game_entry` row and
checked on every append. A fenced container discovers it on its **next write** — the check rides
along on work it was doing anyway, so no heartbeat is needed.

### 6. `GameHost` — the `nextSeq` rollback (hurdle 1)

`GameHost.java:184-185` currently reads:

```java
long firstSeq = nextSeq.getAndAdd(events.size());
journal.append(firstSeq, command, events);
```

An `append` that throws leaves `nextSeq` permanently advanced past a seq range nothing owns. Change
to:

```java
long firstSeq = nextSeq.getAndAdd(events.size());
try {
    journal.append(firstSeq, command, events);
} catch (RuntimeException e) {
    // Safe to un-burn: we are on the single writer thread, `current` has not been
    // published, and fanOut has not run — nothing outside this frame has observed this
    // seq range. `append` is required to be definitive (committed or not), so there is
    // no case where the range is durable and we roll back over it.
    nextSeq.addAndGet(-events.size());
    throw e;
}
```

The rollback's correctness rests entirely on `append` being definitive, which is task 3's job.
Cross-reference the two in comments in both files, so a future reader who weakens either sees why
the other breaks.

Update the `applyOnWriter` javadoc too: it currently says a refusal "touches NOTHING"; it should
also state that a *failed append* likewise leaves `current`, `nextSeq`, and the journal untouched.

### 7. `GameHost` — surface persistence failure as a typed result

`submit` currently wraps any writer exception in `IllegalStateException("the game host's single
writer failed")`, which `CommandHandler` turns into a 500 — uninformative for the two new failure
modes. Add a third variant:

```java
/** The command was legal and reduced, but could not be made durable. Nothing was committed;
    the caller may retry the identical command safely. */
record Unavailable(String reason, boolean fenced) implements SubmitResult {}
```

`SubmitResult` is `sealed … permits Accepted, Refused`, so this also means editing the `permits`
clause — and every exhaustive `switch` over it becomes a compile error until it handles the new
case. That is the desired behavior: the compiler enumerates every call site that must decide what
to do with an undurable command. Work through them rather than adding a `default`.

`CommandHandler` maps it to **503** (`Retry-After`) for a transient failure and **409** for
`fenced = true`. Keep this clearly distinct from the existing **422** rule rejection — conflating
them would tell a client its legal move was illegal.

On the first fenced result, `ServerMain` logs at ERROR and initiates shutdown so the orchestrator
restarts or reaps the container. Signal it; do not `System.exit` from inside the writer thread.

### 8. Completion detection

Add a commit listener to `GameHost` so `persistence` stays out of `host`'s imports:

```java
/** Invoked on the writer thread after each commit, with the newly published state.
    Must not block; must not throw (a listener failure never fails a commit). */
public void onCommit(Consumer<Committed> listener);
```

Wrap the listener call in a try/catch that logs — bookkeeping must never take down a committed game.

On the first terminal state, derived from the existing `GameStatus.of(state)` / the flow stack's
`Frame.GameOverFrame`, call `registry.complete(gameId)`. Do not re-implement any win-condition
logic; the engine's `GameOverFrame` is the authority (§1's relay principle). Idempotent — a resumed
container that folds into an already-terminal state must not double-write.

### 9. `ServerMain` — resume-or-provision

```
MEMORY / FILE                     -> exactly today's behavior, unchanged
POSTGRES + SCBG_GAME_ID present   -> registry.acquire(id)
                                       -> PostgresJournal.load(db, id, engine, lease.epoch())
                                       -> GameHost from the folded state
POSTGRES + SCBG_GAME_ID absent    -> Bootstrap.twoPlayerBaseGame + registry.create + acquire
                                       -> PostgresJournal.create
```

- **`MEMORY` remains the default and its path must not change at all.** Every existing test goes
  through it; assert this with a test rather than by inspection.
- Startup order: `Database.open` → `registry.acquire` → journal load/create → `GameHost` → Javalin.
  If any step fails, exit non-zero with a diagnosable message rather than starting a server that
  cannot persist.
- Add a shutdown hook: stop the Javalin listener, close the `GameHost` writer (draining in-flight
  commands, bounded to a few seconds), close the pool. A SIGTERM'd container should leave a clean
  `ACTIVE` row for the next container to resume.
- **Seat tokens are minted fresh per container** (`InMemorySeats.mint`), so they change across a
  restart. Document this plainly in `ServerMain`'s javadoc and in the "As implemented" note — a
  reader must not discover it from a bug report. (ch. 7 already makes `Seats` an interface so a
  manager can later supply stable signed tokens.)

---

## Tests to write

### Ported from `DurableJournalTest`

`PostgresJournalTest` mirrors the existing durable-journal suite case for case, new backend:

- **Round-trip:** drive a game through `GameHost`, then `PostgresJournal.load` on a fresh
  `Database`; assert the rebuilt `GameState` **equals** the live one.
- **Restart recovery:** provision → play Setup + one round → construct a *new* `GameHost` from
  `load`'s output → assert the rebuilt `current` equals the pre-restart `current` **and** the next
  committed command gets the correct next `seq` (no collision, no gap).
- **Seed fidelity:** the `game` row round-trips `players` (in order), `ruleset` (including a
  non-empty `PSet<Variant>` via `RulesetCodec`), and `seed`.
- **No double-append:** loading a populated journal and committing one new command leaves exactly
  `n + 1` entry rows.

### New

| Test | Asserts |
|---|---|
| `CodecContractTest` (extended) | `OutboundJson` serializes every `Event` permitted subtype; fails the build naming the variant on a gap. Verify it bites by temporarily removing a variant from the reflected set. |
| `GameHostSeqRollbackTest` | With a `Journal` double throwing on the *k*-th append: the failed command's seq range is **reused** by the next successful command; the journal's seqs form a gap-free total order; `current` and the watermark are unchanged by the failure. **Must fail if task 6's try/catch is removed** — verify that. |
| `PostgresJournalIdempotencyTest` | `append` twice with identical arguments leaves exactly one entry and its exact event set, and does not throw. Twice with the same `firstSeq` but a different command throws `JournalFencedException`. |
| `PostgresJournalFencingTest` | Two journals on one `game_id`; bump `epoch` behind the first; its next `append` throws `JournalFencedException` and wrote nothing, while the second's succeeds. |
| `AppendAtomicityTest` | A failure injected between the entry insert and the event insert leaves **neither** committed. |
| `EventPersistenceTest` | After a driven game: `count(game_event) == sum(game_entry.event_count)`; seqs gap-free from 1 to `last_seq`; each stored event equals `OutboundJson.encode` of the event `reduce` emitted; every `entry_first_seq` resolves to a real entry. |
| `EventSeqAlignmentTest` | Stored `game_event.seq` values match, one for one, the seqs `GameHost.fanOut` delivered to a subscriber over the same commands. |
| `GameHostConcurrencyTest` (parameterized) | Re-run the **existing** concurrency test against `PostgresJournal` — it already asserts one gap-free total order and that folding the journal reproduces `current`, the properties most at risk here. Parameterize; do not duplicate. |
| `GameRegistryLeaseTest` | `acquire` on `PROVISIONING` returns epoch 1 and flips to `ACTIVE`; a second returns epoch 2; on `COMPLETED` or an unknown id returns empty. |
| `CompletionDetectionTest` | Driving to `Frame.GameOverFrame` sets `status = 'COMPLETED'` and `ended_at`; a container resumed onto an already-terminal state does not double-write. |
| `ResumeAcrossRestartTest` | Provision → play → close → new `ServerMain.start` with the same `SCBG_GAME_ID` → identical `GameState`, correct next `seq`, epoch incremented by exactly 1. |
| `MemoryModeUnchangedTest` | With `SCBG_PERSISTENCE` unset, `ServerMain.start` touches no persistence class and behaves as before. |
| `JournalFoldTest` | The extracted fold matches pre-extraction `DurableJournal` behavior for a full fold and for a command refused by the current reducer (throws, naming the `firstSeq`). |

**Regression gate:** the whole existing suite green with no database, and `DurableJournalTest`
passing **unedited** after the `JournalFold` extraction.

## Exit checklist

- [x] The drift alarm covers raw `Event`, shipped **before** any event was written.
- [x] `JournalFold` is the single from-scratch fold; `DurableJournalTest` passes unedited.
- [x] `PostgresJournal` implements `Journal` faithfully; entry + events + `last_seq` commit in one
      transaction; event inserts are batched. **Now run against a real PostgreSQL 17 and passes**
      (`PostgresJournalTest`, `EventPersistenceTest` — see "Real execution" below).
- [x] `append` is idempotent and epoch-fenced, and is **definitive** — it never returns or throws
      leaving "did it commit?" unanswered. **`PostgresJournalIdempotencyTest`/`PostgresJournalFencingTest`
      run against real PostgreSQL 17 and pass** — see "Real execution" and the F1 nuance below for
      exactly what this does and doesn't prove.
- [x] Stored event seqs align exactly with what the live fan-out delivered. **`EventSeqAlignmentTest`
      runs against real PostgreSQL 17 and passes.**
- [x] `GameHost` rolls `nextSeq` back on a failed append, and a test proves the rollback is needed —
      **verified empirically, both directions** (see the bite-proof below). No database involved.
- [x] A killed container's replacement rebuilds an identical `GameState` and resumes `seq` correctly.
      **`ResumeAcrossRestartTest` runs against real PostgreSQL 17 and passes**, and the same property
      was independently confirmed at the container level by a real `docker compose restart` (P3
      phase doc).
- [x] Two containers on one game cannot both write; the loser fails fast and stops serving.
      **`PostgresJournalFencingTest` runs against real PostgreSQL 17 and passes.**
- [x] `GameHostConcurrencyTest` parameterized over both backends. **Both the `IN_MEMORY` and
      `POSTGRES` parameters run and pass.**
- [x] Persistence failure ⇒ **503**, fenced ⇒ **409**, both distinct from the **422** rule rejection.
- [x] Completion recorded from the engine's own `GameOverFrame`, idempotently.
      **`CompletionDetectionTest` runs against real PostgreSQL 17 and passes.**
- [x] Seat-tokens-change-on-restart is documented (`ServerMain` javadoc + the note below) and
      asserted in `ResumeAcrossRestartTest`.
- [x] `SCBG_PERSISTENCE=memory` unchanged; full existing suite green with no database — asserted by
      `MemoryModeUnchangedTest`, which **runs**.

## Notes

- **Why `GameHost` assigns the seq rather than the database.** One `reduce` can emit several events
  that must occupy a *contiguous* run (ch. 2), and `first_seq` must be known before the insert for
  the insert to be idempotent. `GameHost` assigning it and the database enforcing uniqueness gives
  both properties.
- **`GameHost.submit` returning implies durability.** Keep the append synchronous — a write-behind
  buffer would quietly break the contract the whole durability story rests on. If append latency
  ever becomes a real problem, the fix is a closer database.
- **Measure the fold on load** and record the number in the "As implemented" note. A 3000-command
  game is a few thousand `engine.reduce` calls; if that is comfortably under a second, no snapshot
  machinery is warranted.

---

## As implemented (P2 — shipped)

> **Update: Docker later became available on this machine (commit `9c018bc`, which bumped
> Testcontainers 1.20.4 → 1.21.4 after Docker 29 rejected 1.20.4's API negotiation outright) and
> every database-backed test in this phase now runs against real PostgreSQL 17 and passes. See "Real
> execution — Docker now available" near the bottom of this note for the actual results, including
> the precise, narrower thing that a passing test suite does **not** settle about F1 below. The
> paragraphs immediately below describe the original, Docker-less implementation pass and are kept
> for history.**

**Result (original pass):** `./gradlew clean build` is green: **190 tests total, 150 passed, 40
skipped, 0 failed** (up from P1's 115/109/6; the total also includes the P3 agent's concurrent work
in this worktree). Wall clock ~6 s for the test task — no hang. The 40 skipped are P1's 6 plus P2's
34 database-backed cases; at the time this section was written, none of them had run against a real
PostgreSQL, because this machine had no Docker. See "UNVERIFIED" further down for the original,
now-superseded risk assessment, and "Real execution" for what actually happened once Docker arrived.

**This note covers two rounds:** the initial implementation, and a subsequent adversarial review that
found **1 Critical and 3 Major defects** in code I had described as correct. The Critical one (F1) was
a genuine hole in the definitive-append contract — the single property this entire phase rests on.
That section, and "Real execution" further down, are the most important things here.

### What shipped

**Main (`src/main/java/scboardgame/server/`):**

| File | Task | What |
|---|---|---|
| `host/JournalFold.java` | 2 | **new.** The one from-scratch replay loop, shared by both backends. |
| `host/DurableJournal.java` | 2 | Delegates to `JournalFold`; keeps only the JSONL framing and the snapshot shortcut's boundary check. |
| `host/Journal.java` | 6, 7 | `append`'s definitive-append contract written down; new `Journal.Fenced` marker. |
| `host/GameHost.java` | 6, 7, 8 | `nextSeq` rollback; `SubmitResult.Unavailable`; `Committed` made public; `onCommit` listener. |
| `http/CommandHandler.java` | 7 | 503 + `Retry-After` / 409-when-fenced mapping. |
| `http/HttpErrorHandling.java` | 7 | Javadoc: 409 is no longer "reserved for a future conflict". |
| `persistence/PostgresJournal.java` | 3 | **new.** The core. |
| `persistence/JournalFencedException.java` | 4 | **new.** |
| `persistence/GameRegistry.java` | 5 | **new.** The `game` row: create / acquire / statusOf / complete. |
| `persistence/CompletionRecorder.java` | 8 | **new.** The commit listener that stamps `COMPLETED`. |
| `persistence/PersistenceException.java` | — | **new, not in the plan.** See "Corrections" below. |
| `ServerMain.java` | 9 | Resume-or-provision; mode switch; pool closed on shutdown. |

**Tests:** `JournalFoldTest`, `GameHostSeqRollbackTest`, `MemoryModeUnchangedTest`,
`PostgresJournalEncodingTest` (all four **run**, no database); `PostgresJournalTest`,
`PostgresJournalIdempotencyTest`, `PostgresJournalFencingTest`, `AppendAtomicityTest`,
`EventPersistenceTest`, `EventSeqAlignmentTest`, `GameRegistryLeaseTest`,
`CompletionDetectionTest`, `ResumeAcrossRestartTest` (all skipped at the time of this original pass —
all now run against real PostgreSQL 17 and pass, see "Real execution" below); plus the `SqlProbe` /
`JournalBackends` test helpers. `CodecContractTest` and `GameHostConcurrencyTest` extended;
`GameDriver` widened to `public` so the `persistence` test package can reuse it.

### The extended drift alarm (task 1) — found nothing, as predicted

Shipped **first**, before a single line of event-persisting code. `Event` has **83 permitted
subtypes** (identical to `RedactedEvent`'s 83, though that is an observation about today's engine,
not a guarantee — the two are asserted independently). The recursive shape walk passed on the very
first run: the only assertion that failed was the deliberately-wrong placeholder surface count,
whose failure message reported `expected: <0> but was: <83>` — i.e. the walk had already succeeded
over all 83. **No codec fix was needed**, exactly as the phase doc predicted.

A permanent bite-proof was added alongside it
(`theRawEventAlarmBitesWhenAVariantCarriesAnUnserializableShape`). The `Event` arm cannot be bitten
by *dropping* a variant the way the `CommandCodec` registry arm can — it walks shapes rather than
comparing two sets — so the bite is demonstrated by feeding the same walker a local record whose
component is a bare class, and asserting the failure names the path (`HypotheticalFutureEvent.opaque`)
and the offending type. A control case (a well-shaped record) asserts the walker is discriminating
rather than merely rejecting everything.

### `GameHostSeqRollbackTest` bite-proof (task 6) — verified empirically, both directions

The try/catch in `applyOnWriter` was **temporarily deleted** (leaving the `throw` in place so the
result type was unchanged) and the test re-run. **Two of the four cases failed, exactly as intended:**

```
aFailedAppendLeavesItsSeqRangeFreeForTheNextCommandToReuse()
  AssertionFailedError: the seq range burned by the failed append must be REUSED by the next
  successful command — otherwise the failure leaves a permanent gap in the total order
  (GameHost.applyOnWriter's rollback, P2 task 6) ==> expected: <10> but was: <12>

theIdenticalCommandCanBeResubmittedAfterATransientFailure()
  AssertionFailedError: the retry must get seq 1: the failed attempt's range was rolled back,
  not burned ==> expected: <1> but was: <4>
```

`expected: <10> but was: <12>` is the hurdle-1 hole made concrete: the failed batch had burned two
seqs and nothing ever claimed them. The rollback was then restored and all four cases pass again.
The other two cases (`aFencedAppendFailureSurfacesAsFencedUnavailable`,
`theThrowingJournalDoubleRecordsNothingForAFailedAppend`) passed in **both** configurations, which
is the control: the failure was specific to the removed rollback, not a broken test.

**This test needs no database** — the failure is injected with a `Journal` test double that throws
on the *k*-th append — so it runs, and keeps biting, on any machine.

### Adversarial review round — 1 Critical + 3 Majors + 6 Minors, all fixed

Because no SQL could be executed here, the coordinator commissioned an independent review briefed to
be "the execution that never happened". It cleared most of the risky surface (the `jsonEquals`
parse-both-sides comparison correctly dodges `jsonb` key-order *and* the `IntNode`/`LongNode` trap;
`setString` + `?::jsonb` is the right binding; the retry path really does get a fresh connection and
transaction with no leak; seq alignment matches `fanOut`; parameter indices line up; every
`Statement`/`ResultSet` is in try-with-resources) — and found the following.

#### F1 (Critical) — `append` could throw over a batch that was already durable

**The definitive-append contract had a hole, and it was in the one place the whole phase rests on.**

Container A holds epoch 1 and appends `firstSeq = 5` with 2 events. The transaction **commits at the
server**, then the socket dies before the acknowledgement — pgjdbc raises `08006`, which `SqlErrors`
classifies retryable. Meanwhile a manager decides A is dead and starts container B, which acquires
epoch 2. On A's retry: statement 1's `WHERE EXISTS (epoch = 1)` no longer matches → 0 rows →
`disambiguate` correctly finds A's own command stored and returns success → **but the old code then
re-ran statement 3**, whose `WHERE epoch = 1` matched nothing → `JournalFencedException` → whole
transaction rolled back → `append` threw.

Seqs 5 and 6 were durable, and yet:
- `entries.add(...)` never ran, so the in-memory list permanently lacked a batch that *is* in the
  archive — SSE backfill would skip it;
- `GameHost.applyOnWriter` rolled `nextSeq` back over a durable range, falsifying its own comment
  ("there is no case where the range is durable and we roll back over it");
- the player who made the move got a **409 for something in the permanent record**.

My comment at the throw site stated the false premise outright — *"The entry above proved our lease
was good"* — when on the `inserted == 0` path the insert returned 0 rows **precisely because the
lease check may have failed**. Writing that sentence down is what should have exposed it; instead it
made the wrong thing read as justified.

**Fix.** Statement 1's outcome is now an explicit two-valued `EntryOutcome`, and
`ALREADY_COMMITTED` **returns immediately without running statements 2 and 3**. The premise that
those statements needed re-running to repair partial state was simply false: all three share **one
transaction**, so a durable entry implies durable events and a durable `last_seq`. There is nothing
to repair, and attempting it could only invent a failure. A container that is durable-and-fenced now
learns it on its *next* append — which is exactly the intended design (no heartbeat; the check rides
on the next write). A WARN is logged on that path so the situation is visible.

I **declined** the reviewer's optional suggestion to also match `e.epoch = ?` inside `disambiguate`.
It sounds like it makes the classification more self-sufficient, but it is actively wrong: a batch
carrying our command at our seq is durable *regardless of which epoch stamped it*, and filtering it
out would drop into the "no entry + epoch moved" branch and throw over a durable batch — reintroducing
F1 by another route. Durability is a property of the row, not of who wrote it. The classification is
already self-sufficient now that statement 3 no longer runs on that path. Reasoning recorded in
`disambiguate`'s javadoc so the next person doesn't re-propose it.

Two regression tests added (`aRetryOfAnAlreadyCommittedBatchSucceedsEvenAfterTheLeaseWasRevoked`,
`theFencingStillSurfacesOnTheNextAppendAfterAnAlreadyCommittedRetry`). **Both now run against real
PostgreSQL 17 and pass** (see "Real execution" below). **Read that result precisely, not as more
than it is:** both tests construct the "already committed, then epoch moved" state directly rather
than racing a real socket failure against a real manager decision, so a pass is genuine evidence the
fix behaves correctly under that constructed state — it is not proof the underlying three-way
interleaving (a lost commit acknowledgement racing a lease revocation) can never occur under a real,
uncontrolled network failure. No test suite reliably forces that race to happen on its own; this fix
remains reasoned-and-verified-under-simulation, not proven impossible in the field.

#### F2 (Major) — `insertEvents` discarded `executeBatch()`

Statement 1 got a rigorous four-case "never guess" disambiguation; statement 2 threw its return value
away. With `ON CONFLICT DO NOTHING`, an event that fails to land reports 0 rather than raising — so
`append` would report success and advance `last_seq` while leaving an entry claiming
`event_count = N` backed by fewer than N rows. Nothing downstream would notice, because events are
derived data and never folded on load: the archive would just be quietly wrong forever.

Counts are now verified. On the only path that reaches it (`INSERTED_NOW`, where the entry did not
exist a moment ago and the composite FK means no event can predate it) **every insert must report
exactly 1**; a 0 means another entry already owns that `seq` — a real collision — and the throw rolls
the transaction back, keeping the append definitive. `SUCCESS_NO_INFO` is not treated as
success-by-default: the code falls back to counting the rows that actually exist in the seq range,
inside the same transaction. `EXECUTE_FAILED` and a short result array are also handled.

#### F3 (Major) — the fold ignored the stored `event_count`

`JournalFold.foldOnto` advanced `seq` by `reduced.events().size()` and never looked at
`record.eventCount()`, even though `V1__initial_persistence.sql` stores it precisely as the
authoritative record of what the reducer emitted at write time.

The failure mode is nastier than it first looks. An engine change makes a recorded command emit 3
events where it once emitted 2 (plan §2 lists four such changes that have **already happened**, with
M11–M13 still ahead). The fold silently advances by 3, `GameHost.resumeSeqFrom` returns a colliding
`nextSeq`, the next append lands on an existing row via `ON CONFLICT`, and `disambiguate` finds a
*different* command at that seq — so the container reports **"another writer owns this game"**. An
operator would go hunting a split-brain that does not exist, for what is actually engine drift.

`foldOnto` now throws when the counts disagree, naming the `firstSeq`, both counts, the delta, and
explicitly stating *"This is engine drift, NOT a second writer"* — steering the reader away from the
exact misdiagnosis the unchecked version produced. **Two `JournalFoldTest` cases added, and they run
without a database**, so this one is genuinely verified: the drift case throws with the right
message, and a healthy journal does not trip the check.

#### F4 (Major) — `GameHostConcurrencyTest[POSTGRES]` never read a row back

Both asserted properties were evaluated against `journal.entriesFrom(0)` — the in-memory
`CopyOnWriteArrayList` that `PostgresJournal` maintains itself, structurally identical to
`InMemoryJournal`'s. The parameter would have passed unchanged if every row landed at the wrong
`seq`, or if no event row were ever written at all. Both the plan and my own note called this the
parameter most likely to expose a real problem, and it was verifying nothing the in-memory parameter
did not already cover.

Added `JournalBackends.verifyPersistedTotalOrder`, called at the end of the test body (a no-op for
the in-memory parameter, so no branching at the call site). It queries the rows: `game_entry` ordered
by `first_seq` must form one contiguous run from 1 with each entry starting where the previous
`event_count` ended; `count(game_event)` must equal `sum(event_count)`; `game.last_seq` must match
the run's end; and stored event seqs must run `1..last_seq` with nothing missing.

#### Minors

- **F5** — the "unreachable" `IllegalStateException` **is** reachable (a concurrent speculative
  insert that rolls back leaves `ON CONFLICT DO NOTHING` reporting 0 with no row to find). Reworded:
  it no longer says "unreachable" or accuses the idempotency scheme, and now tells the reader to
  check for a second live container first. Still throws — with one writer per game it should not
  happen, so failing loudly remains right.
- **F6** — `PersistenceConfig.statementTimeoutMs` was dead config that printed in `toString()` as if
  in effect while `Database` hardcoded its own constant. **Wired through** rather than dropped;
  behavior is unchanged (both were 5000), but tuning it now does something. Javadoc records that it
  was briefly decorative.
- **F7** — `connectionInitSql` applied the 5 s `statement_timeout` to Flyway's connections too.
  Harmless for `V1`, but a future `V2` that backfills a column would die at exactly five seconds with
  `57014`, on a statement that works fine by hand, with the cause nowhere near where anyone would
  look. **Exempted rather than documented**: migration now runs on its own short-lived pool with
  `statement_timeout = 0`, closed before the serving pool is built. Five seconds is right for a
  command on the HTTP path and wrong for a schema migration — separate concerns, now separate pools.
- **F8** — documented both: `acquire`-then-`statusOf` is a two-query race whose value is
  *diagnostic only* and never drives a decision, and `PostgresJournal.load`'s two independent
  transactions are safe **only because the caller holds a fresh lease** that has fenced out any
  other writer — stated as a precondition, with instructions to merge the reads if a future caller
  ever needs to call it without one.
- **F9** — `PostgresJournalIdempotencyTest` now asserts `journal.size() == 1`, and `append` no longer
  double-records in memory: a second identical call left two `Entry` objects for one durable row,
  which `resumeSeqFrom` and SSE backfill would read as two committed batches. "The database is
  idempotent and the cache in front of it is not" is exactly the asymmetry that surfaces much later
  as an unexplainable duplicate. Also fixed the `contains("1")` assertion that could never fail
  because the message embeds a UUID — it now matches `"seq 1 of game"`.
- **F10** — `JournalBackends` documents that its callers deliberately do not truncate (they cannot
  and must not), that isolation comes from a fresh `game_id` per call, and that this holds only while
  JUnit parallel execution is off.
- **Doc drift** — the `commitBatch` comment justifying re-running statements 2 and 3 by "a crash
  between them on that earlier attempt" described a window that cannot exist, since all three are in
  one transaction. The comment is gone along with the code it justified (F1), and `GameHost`'s
  rollback comment has been reconciled: it now names the fact that the obligation sits on the
  `Journal` implementation, that a hole existed there, and that the rollback is only as sound as the
  weakest `append` in the codebase.

### A real bug found in P1's `SqlErrors` — fixed, with a regression test

**`SqlErrors.withRetries` silently destroyed `JournalFencedException`.** Its catch-all
(`catch (Exception e) -> throw new IllegalStateException("unexpected non-SQL failure...", e)`) caught
*unchecked* exceptions too — and `PostgresJournal.append` signals fencing by throwing
`JournalFencedException` (a `RuntimeException`) from inside the transaction, so it was wrapped and
its `Journal.Fenced` marker erased. `GameHost` would then have classified it as transient and
`CommandHandler` would have answered **503 "retry"** instead of **409 "stop"** — a fenced container
retrying forever against a game it no longer owned, which is exactly the split-brain outcome hurdle 3
exists to prevent.

Found by inspection while wiring the two together, then **reproduced with a throwaway test that
failed**, before fixing. `withRetries` now rethrows any `RuntimeException` unchanged and never
retries it (an unchecked failure is definitive, not transient); checked non-SQL exceptions are still
wrapped loudly. Two permanent cases were added to `SqlErrorsTest`
(`anUncheckedFailureIsRethrownUnchangedAndNeverRetried`, `aCheckedNonSqlFailureIsStillWrappedLoudly`)
— **both run without a database**, so this cannot silently regress on a machine with no Docker, which
is precisely where it would otherwise have been invisible until `PostgresJournalFencingTest` ran
somewhere else.

This is worth flagging beyond the fix itself: it is a defect that only existed *at the seam between*
two phases, where neither phase's own tests looked. P1 could not have caught it (nothing threw an
unchecked exception through `withRetries` yet); the P2 tests that would have caught it
(`PostgresJournalFencingTest` and the rest of the DB-backed suite) all skipped at the time this fix
was made, and now run against real PostgreSQL 17 and pass, confirming the fenced path really does
answer 409 rather than retrying forever (see "Real execution" below).

### Corrections and deviations from the plan

1. **`SQLException` cannot cross the `persistence` package boundary — `PersistenceException` added.**
   The plan's signatures (`GameRegistry.create/acquire/complete`, `PostgresJournal.load`) imply
   checked `SQLException`, and P1's note explicitly recommends composing
   `SqlErrors.withRetries(... db.inTransaction(...))`, both of which declare it. But
   `ArchitectureTest.jdbcIsConfinedToThePersistencePackage` forbids any class outside `persistence`
   from depending on `java.sql..` — and a method declaring `throws SQLException` forces exactly that
   on its caller, so `ServerMain` (task 9) would fail the build. **The rule was doing its job.** Every
   `persistence` entry point now wraps into the unchecked `PersistenceException`, whose `getCause()`
   is always the original. `JournalFencedException` deliberately does *not* go through it — callers
   must still be able to distinguish it.

2. **`PostgresJournal.create` does not write the `game` row**, contradicting task 3's signature
   (`create(db, gameId, seed, catalogSchemaVersion, epoch)`, "Fresh game: writes the `game` row").
   **Task 3 and task 9 contradict each other here:** task 9's own flow is
   `registry.create + acquire -> PostgresJournal.create`, i.e. the row already exists by then.
   Following task 3 literally would put the same `INSERT` in two classes, and the second copy would
   skip the `PROVISIONING` state and the epoch bump the whole fencing scheme rests on. Task 9's flow
   was followed; `catalogSchemaVersion` is gone from the signature since it has nothing to do there.
   **Suggested plan fix:** amend task 3's signature to `create(db, gameId, seed, epoch)` and reword
   it as "attaches to an already-provisioned row".

3. **`GameRegistry.statusOf` added.** Task 5 requires `acquire` to return `Optional` *and* startup
   to "fail with a message naming the game's actual status" — an `Optional.empty()` carries no
   status. A separate read satisfies both without changing `acquire`'s shape.

4. **`Journal.Fenced` marker added in `host`.** Task 7 needs `GameHost` to classify a fencing
   failure, but task 8's whole premise is that `host` must not import `persistence`. A bare marker
   interface declared in `host` and implemented by `persistence.JournalFencedException` resolves it
   with no dependency inversion. The plan did not say how this was to be bridged.

5. **`GameHost.Committed` made public.** Task 8 literally specifies
   `onCommit(Consumer<Committed> listener)`; `Committed` was private.

6. **`ServerMain.start` gained a 4-arg overload taking an explicit `PersistenceConfig`**, for the
   same reason `PersistenceConfig.fromMap` exists in P1 — a JVM cannot portably mutate its own
   environment, and `ResumeAcrossRestartTest`/`MemoryModeUnchangedTest` must vary it.
   `ServerMain.Running` gained a nullable `database` component so `stop()` can close the pool.

7. **The shared fold's refusal message dropped the word "durable"** ("journal replay failed at
   firstSeq N: …" rather than "durable journal replay failed…"). It is now shared with a
   database-backed journal, where the old wording pointed at the wrong backend. Verified by grep
   that nothing asserts the literal string.

8. **`FILE` mode shares `MEMORY`'s `ServerMain` path.** `ServerMain` never constructed a
   `DurableJournal` before P2 and does not now — S6 wires that at the `GameHost` construction site.
   Task 9's table lists them together ("exactly today's behavior") and that is what shipped, but the
   line is worth reading as "`FILE` is not yet reachable from `ServerMain`" rather than as a claim
   that it is.

### Seat tokens change on restart (task 9, explicitly)

**Seat bearer tokens are minted fresh in every container** (`InMemorySeats.mint`, called from
`ServerMain`'s shared wiring), so **they change across a restart**. A client holding a token from the
container that just died will get **401** from its replacement and must obtain a new one out of band.
This is stated in `ServerMain`'s class javadoc and asserted (not merely documented) in
`ResumeAcrossRestartTest`, so a future move to stable signed tokens shows up as a deliberate change
rather than a silent one. ch. 7 already makes `Seats` an interface precisely so a manager can supply
stable tokens later; nothing in P2 needed to change for that to remain possible.

### The fold-timing measurement — taken, short of the plan's target scale

The phase's Notes ask for a fold-on-load timing number ("a 3000-command game is a few thousand
`engine.reduce` calls; if that is comfortably under a second, no snapshot machinery is warranted").
**Measured: a 447-command, 447-entry journal folds cold in 23.7 ms** via `PostgresJournal.load`
against real PostgreSQL 17 — a real number, not a synthetic in-memory fold, so it includes the
`SELECT ... ORDER BY first_seq` and `CommandCodec.decode` of every row, exactly the part that is new
in this backend. **The plan's 3000-command scenario was not reached.** Every seed tried against the
only catalog fixture that exists (`CatalogFixtures.m1Stub()`) reaches a conquest-point Normal
Victory within roughly 250–500 commands — a property of current engine content, not a measurement
shortfall, and reaching a fixture that supports a genuinely multi-thousand-command game needs more
catalog content than exists today. **Do not extrapolate 23.7 ms at 447 commands to the 3000-command
case** — the fold is a linear replay, so the number would scale, but that is an extrapolation, not a
measurement, and remains open. At 447 commands there is no evidence a snapshot mechanism is needed;
that conclusion should be revisited once a fixture reaches the plan's intended scale.

### UNVERIFIED — no Docker on this machine (original finding; see "Real execution" below)

Confirmed again at the start of this phase: **no `docker` and no `podman` binary exists here.** Every
database-backed test below was written completely and correctly against `PostgresTestBase`, and
**every one of them reported SKIPPED, never passed.** Describing any of them as passing would be
false at the time this was written — see "Real execution" further down for what changed.

**Runs for real and passes** (no database, genuinely executed):
`CodecContractTest` (incl. both new raw-`Event` cases), `JournalFoldTest` (**11** cases, including
the two new F3 engine-drift cases), `GameHostSeqRollbackTest` (4 cases, plus the bite-proof above),
`MemoryModeUnchangedTest` (5 cases), `PostgresJournalEncodingTest` (7 cases —
`jsonEquals`/`decodeSeed`, deliberately split out of the DB-backed classes so they execute
everywhere), `SqlErrorsTest`'s two new fencing-survival cases, `DurableJournalTest` **unedited**,
`GameHostConcurrencyTest[IN_MEMORY]`, and the entire pre-existing suite.

**Of the review round's four significant fixes, only F3's was verified at this point.** F3 lives in
the fold, which needs no database, so its two new tests genuinely executed from the start. **F1, F2
and F4 were, at this point in the work, all reasoned, not executed** — F1's two regression tests and
F4's row-level verification both skipped here. F1 in particular is a correctness argument about a
three-way interleaving of commit, network failure and lease revocation that had never been run — see
"Real execution" below for what running it (as a constructed reproduction, not a real race) does and
does not establish.

**Skipped at this point, therefore unverified against a real PostgreSQL (resolved below):**

- **Every line of SQL in `PostgresJournal` and `GameRegistry` had never been executed.** Syntax,
  the `INSERT ... SELECT ... WHERE EXISTS ... ON CONFLICT DO NOTHING` shape, `UPDATE ... RETURNING`
  read via `executeQuery`, the `?::jsonb` casts, `setObject(n, UUID)` binding, and `ResultSet`
  column-label lookups were correct **by inspection only** at this point.
- **`append`'s definitiveness — the load-bearing claim of this phase — was unproven at this point.**
  In particular the 0-row disambiguation's four-case table: the "our own command already committed"
  success path, the two fencing paths, and the "should be impossible" loud path. `GameHost`'s
  `nextSeq` rollback is *verified* to roll back correctly, but its *correctness argument* depends on
  this. **Review found one real hole here (F1) purely by reading; the fix for it now runs and
  passes — see "Real execution" for precisely what that does and does not prove.**
- **F2's event-count verification had never seen a real `executeBatch()` return value at this
  point.** Whether pgjdbc reports per-row counts or `SUCCESS_NO_INFO` for a batched `INSERT ... ON
  CONFLICT DO NOTHING` at this batch size is exactly the kind of driver detail that cannot be settled
  by inspection — now resolved, see "Real execution."
- **F7's separate migration pool had never been opened at this point.** `Database.open` builds, uses
  and closes a second Hikari pool before the serving pool exists; that sequencing is now exercised by
  every real-database test run, since every one of them goes through `Database.open`.
- **Transaction atomicity** (`AppendAtomicityTest`) — including whether the `BEFORE INSERT` trigger
  used to inject the failure behaves as expected, and whether its `P0001` SQLState is classified
  non-retryable as intended.
- **Epoch fencing end to end** (`PostgresJournalFencingTest`), **event/seq alignment**
  (`EventSeqAlignmentTest`, `EventPersistenceTest`), **the lease state machine**
  (`GameRegistryLeaseTest`), **completion detection** (`CompletionDetectionTest`, which additionally
  assumes a driven game reaches `GameOverFrame` within 60 rounds — itself unmeasured), and
  **resume across restart through `ServerMain`** (`ResumeAcrossRestartTest`).
- **`GameHostConcurrencyTest[POSTGRES]`** — the parameter most likely to expose a real problem,
  since it is the only place concurrent submission meets the network-backed append.
- Everything P1 already listed as unverified (`Database.open`'s session settings, the migration, the
  schema constraints, the container harness itself) was **still** unverified at this point, and P2
  was built directly on top of it.

**At the time this was written, whoever next had Docker was told to run `./gradlew test` first and
expect to find real defects in the SQL** — a first draft of this much unexecuted SQL passing on the
first try would be surprising. See "Real execution" immediately below for what actually happened.

### Real execution — Docker now available

Docker later became available on this machine. Testcontainers was bumped **1.20.4 → 1.21.4**
(commit `9c018bc`) after it turned out Docker 29 rejected 1.20.4's docker-java handshake outright
(it negotiates API 1.32; Docker 29 requires ≥1.40) — every DB-backed test had therefore never even
attempted to start a container, not merely skipped for lack of one. The availability gate was also
fixed to recover and log the underlying failure at WARN rather than swallowing it, so a machine with
Docker present-but-broken no longer looks identical to one with no Docker at all. `./gradlew
--stop` was required first, since the Gradle daemon caches Testcontainers' availability check.

**Result: 190 tests, 190 passed, 0 skipped, 0 failed against real PostgreSQL 17** — independently
confirmed on a restarted Gradle daemon, with a real `postgres:17-alpine` container confirmed running
mid-suite. Every test this section listed as skipped now runs and passes on the first execution:
`MigrationTest`, `SchemaConstraintTest`, `PostgresJournalTest`, `PostgresJournalIdempotencyTest`,
`PostgresJournalFencingTest`, `AppendAtomicityTest`, `EventPersistenceTest`, `EventSeqAlignmentTest`,
`GameRegistryLeaseTest`, `CompletionDetectionTest`, `ResumeAcrossRestartTest`, and
`GameHostConcurrencyTest[POSTGRES]`. **No production code changed and no test was weakened to get
here** — every SQL statement, transaction shape, and disambiguation branch this note previously
described as "correct by inspection only" ran for real and behaved as designed, including F2's
`executeBatch()` counting (pgjdbc's real return values matched what the code already handled) and
F7's separate migration pool (opened, used, and closed without incident on every real-database test
run).

**What this genuinely settles, and what it precisely does not.** All 40 tests passing on first
execution, including every one the adversarial review flagged as high-risk, is real and meaningful
evidence — it is not the "first draft of unexecuted SQL is unlikely to survive contact with a real
database" outcome this note predicted, and that prediction turning out wrong is itself worth
recording. But **F1's regression tests passing does not prove the Critical defect's underlying
interleaving is now impossible.** `aRetryOfAnAlreadyCommittedBatchSucceedsEvenAfterTheLeaseWasRevoked`
and `theFencingStillSurfacesOnTheNextAppendAfterAnAlreadyCommittedRetry` construct the "already
committed, then epoch moved" state directly, by design — that is the only practical way to test it
deterministically. They do not, and cannot, force a real socket to die at the exact instant a commit
lands at the server while a manager simultaneously decides the container is dead and starts a
replacement. A passing result here is genuine evidence the fix behaves correctly under the state the
review identified as dangerous; it is not proof that no interleaving of a real commit, a real lost
acknowledgement, and a real lease revocation can ever produce a different outcome. Treat F1 as
**fixed and verified under a faithful, constructed reproduction of its failure mode** — the
strongest claim the evidence supports, not "proven absent."

**The fold-timing measurement** was taken in this same session — see the dedicated section above
(23.7 ms at 447 commands; the plan's 3000-command scenario was not reachable with the engine content
available today).
