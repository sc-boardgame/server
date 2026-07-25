# P1 — `PostgresJournal` + writer hardening

> Phase 1 of the [persistence plan](../plan.md). Depends on P0.
> **The load-bearing phase.** Everything else is additive behind what this establishes.

## Goal

Back the existing `Journal` interface with PostgreSQL, and harden `GameHost`'s writer for a commit
path that can now genuinely fail. When P1 is done, a container can be killed mid-game and a
replacement container pointed at the same `game_id` rebuilds an identical `GameState` and resumes
the `seq` counter correctly — proven against a real database.

P1 also fixes two pre-existing latent defects
([plan.md hurdles 1 and 2](../plan.md#4-hurdles-and-which-phase-clears-each)) that local-fsync
durability keeps dormant and a network round trip makes routine. **Do not defer them** — every
later phase writes through this path.

## Depends on / unblocks

- **Depends on:** P0 (`Database`, `PersistenceConfig`, `SqlErrors`, the schema, `BuildInfo`, `CatalogRef`).
- **Unblocks:** P2 (event archive extends `append`), P3 (lifecycle extends the same `game` row).

## Engine surface touched

`GameState.newGame(players, ruleset, seed)` and `Engine.reduce` for the fold — the same two calls
`DurableJournal.fullFold` already makes. **No new engine calls.**

---

## Tasks

### 1. `host/JournalFold.java` — extract the fold once

`DurableJournal.fullFold` and `tryShortcut` contain the canonical replay loop. `PostgresJournal`
needs exactly the same logic. **Extract it rather than copying it** — two divergent fold
implementations is the single most dangerous outcome of this phase.

```java
public final class JournalFold {

    public record Record(long firstSeq, int eventCount, Command command) { … }

    public record Result(GameState state, List<Journal.Entry> entries, long nextSeq) { … }

    /** Folds from newGame(seed) through every record, in order, via engine.reduce. */
    public static Result fromScratch(Journal.Seed seed, List<Record> records, Engine engine);

    /** Folds only the tail after `watermark`, starting from `state`. Empty if `watermark`
        does not align with a real record boundary. */
    public static Optional<Result> fromSnapshot(GameState state, long watermark,
                                                List<Record> records, Engine engine);
}
```

Placed in `host/`, **not** `persistence/`: `persistence` already depends on `host` (for `Journal`),
and putting the shared fold in `persistence` would invert that into a cycle.

Preserve, verbatim, the properties `DurableJournal` documents and its tests already assert:
- Replay calls `engine.reduce` **directly, never `GameHost.submit`** — this is what prevents
  double-append (S6 Hazard A).
- A refused command during replay throws with the offending `firstSeq` and command named.
- `fromSnapshot` returns empty (never throws) on a misaligned watermark, so the caller falls back
  to `fromScratch`. **A snapshot can only ever save work, never change the answer, and never fail
  a load** (S6 Hazard B).

Then rewrite `DurableJournal` to delegate to it. `DurableJournalTest` must pass **unchanged** —
that is the proof the extraction was behavior-preserving. If a test needs editing, the extraction
is wrong.

### 2. `persistence/JournalFencedException.java`

```java
/** This container's epoch lease was revoked, or another writer owns a seq we tried to claim.
    Fatal and non-retryable: two containers are live for one game. */
public final class JournalFencedException extends RuntimeException { … }
```

Distinct type because the handling is distinct: a retryable I/O failure rejects one command; a
fencing failure means this process must stop serving the game entirely (P3 acts on it).

### 3. `persistence/PostgresJournal.java` — the core

```java
public final class PostgresJournal implements Journal {

    public record Loaded(GameState current, PostgresJournal journal, long nextSeq) {}

    /** Fresh game: writes the `game` row (status PROVISIONING, epoch 0) and returns an empty journal. */
    public static PostgresJournal create(Database db, UUID gameId, Journal.Seed seed,
                                         CatalogRef catalog, int epoch);

    /** Resume: reads the seed from `game`, folds every `game_entry` row, returns the rebuilt state. */
    public static Loaded load(Database db, UUID gameId, Engine engine, int epoch);

    @Override public Seed seed();
    @Override public void append(long firstSeq, Command command, List<Event> events);
    @Override public List<Entry> entriesFrom(long seq);
    @Override public int size();
}
```

Deliberately mirrors `DurableJournal`'s shape — `create`/`load`/`Loaded(state, journal, nextSeq)` —
so `AdminHandlers` and `ServerMain` wire it the same way and P3's changes stay small.

**`append` — the one method that must be exactly right.** Implement
[`../schema.md §4.1`](../schema.md#41-append-p1--idempotent-and-fenced-in-one-round-trip):

1. Encode: `CommandCodec.encode(command)`; `CommandActor.actorOf(command).leader()` for `actor`.
   (`CommandActor` already exists in `auth/` and reflects the `player` record component — **the
   `Journal` interface does not need to change to carry the actor.**)
2. Run the conditional idempotent insert inside `SqlErrors.withRetries`.
3. On 0 rows updated, run the disambiguation query and apply the four-way table in schema.md §4.1.
   **Never guess.** In particular: "a previous attempt committed the identical command" is a
   *success*, and this is the only thing that makes retry-after-ambiguous-failure safe.
4. Only after a definitive commit, add the `Entry` to the in-memory list.

`entriesFrom`/`size` are served from the in-memory list, exactly as `DurableJournal` does — P1
changes nothing about SSE backfill. Bounding that list is [P2](p2-event-archive.md)'s task.

Encoding the command on the writer thread is a deliberate choice: it keeps the "what was
committed" bytes identical to what the retry path compares against, and Jackson encoding of a
single command is microseconds.

### 4. `GameHost` — the `nextSeq` rollback (hurdle 1)

`GameHost.java:184-185` currently reads:

```java
long firstSeq = nextSeq.getAndAdd(events.size());
journal.append(firstSeq, command, events);
```

An `append` that throws leaves `nextSeq` permanently advanced past a seq range nothing owns — a
gap in the total order that `GameHostConcurrencyTest` asserts against and that SSE resume (ch. 5)
depends on. Change to:

```java
long firstSeq = nextSeq.getAndAdd(events.size());
try {
    journal.append(firstSeq, command, events);
} catch (RuntimeException e) {
    // Safe to un-burn: we are on the single writer thread, `current` has not been
    // published, and fanOut has not run — nothing outside this frame has observed
    // this seq range. `append` is required to be definitive (committed or not), so
    // there is no case where the range is durable and we roll back over it.
    nextSeq.addAndGet(-events.size());
    throw e;
}
```

**The correctness of this rollback rests entirely on `append` being definitive**, which is task 3's
job. Cross-reference the two in comments in both files — a future reader who weakens either one
must see why the other breaks.

Also update the `applyOnWriter` javadoc: today it says a refusal "touches NOTHING"; it should now
also state that a *failed append* likewise leaves `current`, `nextSeq`, and the journal untouched.

### 5. `GameHost` — surface the failure as a typed result

`submit` currently wraps any writer exception in `IllegalStateException("the game host's single
writer failed")`, which `CommandHandler` will turn into a 500. That is acceptable but uninformative
for the two new failure modes. Add a third `SubmitResult` variant:

```java
/** The command was legal and reduced, but could not be made durable. Nothing was committed;
    the caller may retry the identical command safely. */
record Unavailable(String reason, boolean fenced) implements SubmitResult {}
```

`SubmitResult` is `sealed … permits Accepted, Refused`, so this also means editing the `permits`
clause — and every exhaustive `switch` over it becomes a compile error until it handles the new
case. That is the desired behavior (the compiler enumerates every call site that must decide what
to do with an undurable command); work through them rather than adding a `default`.

`CommandHandler` maps it to **HTTP 503** with `Retry-After`, and `fenced = true` additionally
signals P3 to shut the container down. Distinguish clearly in the response body between "the engine
rejected your command" (422, existing) and "we could not persist it" (503, new) — conflating them
would tell a client its legal move was illegal.

### 6. `ServerMain` / `AdminHandlers` — wiring (minimal in P1)

Keep this small; P3 owns the real lifecycle.

- `ServerMain.start` reads `PersistenceConfig.fromEnvironment()`. For `MEMORY`/`FILE`, behavior is
  **byte-for-byte what it is today**. For `POSTGRES`:
  - `SCBG_GAME_ID` present and the row exists → `PostgresJournal.load` + resume.
  - Otherwise → provision via `Bootstrap.twoPlayerBaseGame` + `PostgresJournal.create`.
  - Epoch is hardcoded to `1` in P1 (`create` sets it, `load` reads it). The real lease is P3.
- `AdminHandlers.POST /admin/bootstrap` gains an optional `"gameId"` field selecting the Postgres
  path. The existing `journalFile`/`resumeJournalFile` paths keep working untouched.

---

## Tests to write

### Ported from `DurableJournalTest` (Testcontainers)

`PostgresJournalTest` should mirror the existing durable-journal suite case for case — same
scenarios, new backend:

- **Round-trip:** drive a game through `GameHost`, then `PostgresJournal.load` in a fresh
  `Database`, and assert the rebuilt `GameState` **equals** the live one.
- **Restart recovery:** provision → play Setup + one round → construct a *new* `GameHost` from
  `load`'s output → assert the rebuilt `current` equals the pre-restart `current` **and** the next
  committed command receives the correct next `seq` (no collision, no gap).
- **Seed fidelity:** the `game` row round-trips `players` (in order), `ruleset` (including a
  non-empty `PSet<Variant>` via `RulesetCodec`), and `seed`.
- **No double-append:** loading a populated journal and immediately committing one new command
  leaves exactly `n + 1` rows — the fold must never re-enter the writer.

### New, specific to this phase

| Test | Asserts |
|---|---|
| `GameHostSeqRollbackTest` | With a `Journal` double that throws on the *k*-th append: the failed command's seq range is **reused** by the next successful command; the journal's seqs form a gap-free total order; `current` and the watermark are unchanged by the failure. **This test must fail if the try/catch in task 4 is removed** — verify that. |
| `PostgresJournalIdempotencyTest` | Calling `append(firstSeq, cmd, events)` twice with identical arguments leaves exactly one row and does not throw. Calling it twice with the *same* `firstSeq` but a *different* command throws `JournalFencedException`. |
| `PostgresJournalFencingTest` | Two `PostgresJournal` instances on one `game_id`; bump `epoch` behind the first; assert its next `append` throws `JournalFencedException` and wrote nothing, while the second's succeeds. |
| `PostgresJournalRetryTest` | A definitively-failing append (e.g. a revoked table grant, or a `Database` double that always throws a `42501`) is **not** retried and surfaces as `Unavailable(fenced=false)`; a transient `08006` **is** retried and then succeeds. |
| `GameHostConcurrencyTest` (parameterized) | Re-run the **existing** concurrency test against `PostgresJournal`. It already asserts one gap-free total order and that folding the journal reproduces `current` — which is exactly the property most at risk here. Parameterize rather than duplicating. |
| `JournalFoldTest` | The extracted fold produces identical results to the pre-extraction `DurableJournal` behavior for: full fold, aligned snapshot, misaligned snapshot (falls back, never throws), and a command refused by the current reducer (throws, naming the `firstSeq`). |

**Regression gate:** the whole existing suite must stay green with no database
(`SCBG_PERSISTENCE` unset), and `DurableJournalTest` must pass **unedited** after the
`JournalFold` extraction.

## Exit checklist

- [ ] `JournalFold` is the single fold implementation; `DurableJournal` delegates to it and
      `DurableJournalTest` passes unedited.
- [ ] `PostgresJournal.create`/`load`/`append`/`entriesFrom`/`size` implement `Journal` faithfully.
- [ ] `append` is idempotent and epoch-fenced per schema.md §4.1, and is **definitive** — it never
      returns or throws while leaving "did it commit?" unanswered.
- [ ] `GameHost` rolls `nextSeq` back on a failed append, and a test proves the rollback is needed.
- [ ] A killed container's replacement rebuilds an identical `GameState` and resumes `seq` correctly.
- [ ] `GameHostConcurrencyTest` is green against Postgres.
- [ ] A persistence failure surfaces as **503**, clearly distinct from a **422** rule rejection.
- [ ] `SCBG_PERSISTENCE=memory` (the default) is unchanged; the full existing suite is green with
      no database.

## Notes

- **Why not let the database assign the seq?** Because one `reduce` can emit several events that
  must occupy a *contiguous* run (ch. 2), and because `firstSeq` has to be known before the insert
  for the insert to be idempotent. `GameHost` assigning it and the database enforcing uniqueness
  is the combination that gives both properties.
- **Why keep `entriesFrom` in memory in P1?** Because reading entries back from the database would
  require reconstructing typed `Event`s, and there is no inbound event decoder
  ([plan.md hurdle 5](../plan.md#4-hurdles-and-which-phase-clears-each)). P2 bounds the list
  instead. Do not try to solve this here.
- **Do not add a write-behind buffer or an async append.** `GameHost.submit` returning implies the
  command is durable; making the append asynchronous quietly breaks the contract that the whole
  durability story rests on. If append latency ever becomes a real problem, the fix is a closer
  database, not a weaker promise.

---

## As implemented (P1 — not started)

_Record here when the phase closes._
