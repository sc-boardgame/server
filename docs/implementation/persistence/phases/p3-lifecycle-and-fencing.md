# P3 — Lifecycle, epoch lease, manager seam

> Phase 3 of the [persistence plan](../plan.md). Depends on P1.
> Can be built **in parallel with [P2](p2-event-archive.md)** — the two touch disjoint files.

## Goal

Make the container lifecycle real: take an epoch lease on startup so two containers can never both
write one game, resume-or-provision automatically from `SCBG_GAME_ID`, drive the `game` row through
its state machine, and detect game completion so the manager can reap the container.

P1 made resume *possible* when handed a `gameId`. P3 makes it **automatic** and **safe against
split-brain** — a failure mode that does not exist in the one-process-forever topology and that
nothing in the current design docs covers.

## Depends on / unblocks

- **Depends on:** P1 (`PostgresJournal.create`/`load`, the epoch-checked append, `JournalFencedException`).
- **Unblocks:** the manager (this phase delivers the contract in [plan.md §7](../plan.md#7-the-manager-contract-what-p0p3-deliver)); P4's "completed games only" scope check.
- **Parallel-safe with P2:** P3 owns `ServerMain`, `bootstrap/`, `http/ReadHandlers`, and a new
  `persistence/GameRegistry`. P2 owns `PostgresJournal.append`, the codec, and the entry ring. The
  `game` table's DDL is frozen in P0, so neither blocks the other.

## Engine surface touched

`GameStatus.of(GameState)` (existing server-side derived read) and `Frame.GameOverFrame` via the
flow stack, for completion detection. **No new engine calls** — the server relays, it does not
re-derive (§1's relay principle).

---

## Tasks

### 1. `persistence/GameRegistry.java` — the `game` row's lifecycle

The one class that owns the `game` row outside of `PostgresJournal`'s seed read.

```java
public final class GameRegistry {

    /** Manager-side (also used by standalone provisioning): create a PROVISIONING row. */
    public UUID create(Journal.Seed seed, CatalogRef catalog, BuildInfo versions);

    /** Container startup: take the lease. Bumps epoch, moves PROVISIONING -> ACTIVE,
        stamps started_at. Empty if the game is COMPLETED/ABANDONED or absent. */
    public Optional<Lease> acquire(UUID gameId);

    /** Terminal: stamp status/ended_at/outcome. Idempotent. */
    public void complete(UUID gameId, JsonNode outcome);

    /** Non-terminal give-up (container shutting down cleanly mid-game). Leaves status ACTIVE
        so the next container can resume; used for observability, not correctness. */
    public void release(UUID gameId);

    public record Lease(UUID gameId, int epoch, Journal.Seed seed, String catalogHash) {}
}
```

`acquire` runs exactly [`../schema.md §4.4`](../schema.md#44-epoch-lease-p3):

```sql
UPDATE game
SET epoch = epoch + 1,
    status = CASE WHEN status = 'PROVISIONING' THEN 'ACTIVE' ELSE status END,
    started_at = COALESCE(started_at, now())
WHERE id = :game_id AND status IN ('PROVISIONING', 'ACTIVE')
RETURNING epoch;
```

**Zero rows returned means refuse to start.** A container must never resurrect a `COMPLETED` game —
that would append past a final state and corrupt the archive. Fail startup with a message naming
the game's actual status.

The returned `epoch` is threaded into `PostgresJournal`, which stamps it on every `game_entry` row
and checks it on every append. A container that has been fenced discovers it on its **next write**,
not on a heartbeat — no extra machinery, and the check is already in the append path from P1.

### 2. `ServerMain` — resume-or-provision

Replace the unconditional `Bootstrap.twoPlayerBaseGame` startup with a branch on
`PersistenceConfig`:

```
MEMORY / FILE                      -> exactly today's behavior, unchanged
POSTGRES + SCBG_GAME_ID present    -> registry.acquire(id)
                                        -> PostgresJournal.load(db, id, engine, lease.epoch())
                                        -> GameHost from the folded state
POSTGRES + SCBG_GAME_ID absent     -> Bootstrap.twoPlayerBaseGame + registry.create + acquire
                                        -> PostgresJournal.create   (dev/standalone convenience)
```

Constraints:

- **`MEMORY` remains the default and its path must not change at all.** Every existing test goes
  through it. Assert this with a test, not by inspection.
- Seat tokens are minted fresh per container (`InMemorySeats.mint`). On resume this means **tokens
  change across a restart** — a real consequence of the ephemeral model that the current in-memory
  `Seats` design implies. Document it plainly in the "As implemented" note and in
  `ServerMain`'s javadoc; do not quietly paper over it. Persisting seats is a manager concern
  (ch. 7 already says `Seats` is an interface precisely so a manager can supply signed tokens) and
  is **out of scope here** — but a reader must not discover this from a bug report.
- Startup ordering: `Database.open` → `registry.acquire` → journal load/create → `GameHost` →
  Javalin. If any step fails, exit non-zero with a diagnosable message rather than starting a
  server that cannot persist.

### 3. Completion detection

After each committed batch, check whether the game has ended and, once, mark it.

- Derive from the existing `GameStatus.of(state)` / the flow stack's `Frame.GameOverFrame`. **Do
  not re-implement any win-condition logic** — that is the relay principle, and the engine's
  `GameOverFrame` is the authority.
- Where to hook: a `GameHost` commit listener is cleanest and keeps `persistence` out of `host`'s
  imports. Add:
  ```java
  /** Invoked on the writer thread after each commit, with the newly published state.
      Must not block; must not throw (a listener failure never fails a commit). */
  public void onCommit(Consumer<Committed> listener);
  ```
  Wrap the listener call in a try/catch that logs — a bookkeeping failure must never take down a
  committed game.
- On the first terminal state: `registry.complete(gameId, outcome)` with the winner/end-reason as
  JSON, `status = 'COMPLETED'`, `ended_at = now()`. Idempotent — a resumed container that folds
  into an already-terminal state must not double-write.
- Then keep serving reads (clients still want the final view) but reject further commands.

### 4. Handle `JournalFencedException` — stop serving

A fenced append means another container owns this game. The correct response is to **stop**, not to
retry or continue in memory:

- `GameHost` surfaces it as `SubmitResult.Unavailable(reason, fenced = true)` (the variant P1 added).
- `CommandHandler` returns **409 Conflict** for `fenced = true` (distinct from the 503 for a
  transient persistence failure) with a body saying this instance no longer owns the game.
- `ServerMain` registers a handler that, on the first fenced result, logs at ERROR and initiates
  shutdown so the orchestrator restarts or reaps it. Do not `System.exit` from inside the writer
  thread — signal it and let the shutdown path run.

**Rationale worth stating in the code:** continuing to serve reads from a state that another
container is now advancing past means handing clients a silently-diverging view. Stopping is the
honest failure.

### 5. `GET /api/health` — report what actually matters

Extend the existing endpoint (`ReadHandlers`) to report persistence state:

```json
{ "apiVersion": 1, "status": "ok",
  "persistence": { "mode": "postgres", "reachable": true, "gameId": "…", "epoch": 3,
                   "lastSeq": 412, "gameStatus": "ACTIVE" } }
```

- `reachable` from a cheap `SELECT 1` with a short timeout, **cached for ~1 s** — a health endpoint
  that opens a connection per probe is its own outage under an aggressive liveness check.
- Distinguish liveness from readiness: return **200** while the process is up but the database is
  briefly unreachable (restarting it would not help), and **503** once fenced or once the lease is
  provably lost (restarting *is* the right response). Getting this backwards causes restart storms.

### 6. Graceful shutdown

Add a JVM shutdown hook that stops the Javalin listener, closes the `GameHost` writer (draining
in-flight commands), calls `registry.release`, and closes the pool — in that order. A container
killed with SIGTERM should leave a clean `ACTIVE` row that the next container resumes, not a
half-open transaction.

Respect the orchestrator's grace period: the drain must be bounded (a few seconds), after which
outstanding submissions are refused rather than waited on indefinitely.

---

## Tests to write

| Test | Asserts |
|---|---|
| `GameRegistryLeaseTest` | `acquire` on a `PROVISIONING` row returns epoch 1 and flips to `ACTIVE`; a second `acquire` returns epoch 2; `acquire` on `COMPLETED` returns empty; `acquire` on an unknown id returns empty. |
| `SplitBrainTest` | **The phase's headline proof.** Container A acquires (epoch 1) and commits; container B acquires (epoch 2) and commits; assert A's next command fails with `fenced = true`, wrote nothing, and that the journal is a single gap-free order with no interleaved corruption. |
| `ResumeAcrossRestartTest` | Provision → play Setup + a round → close the `GameHost` → new `ServerMain.start` with the same `SCBG_GAME_ID` → assert identical `GameState`, correct next `seq`, and epoch incremented by exactly 1. |
| `CompletionDetectionTest` | Drive a game to `Frame.GameOverFrame`; assert `status = 'COMPLETED'`, `ended_at` set, `outcome` populated; assert a subsequent command is rejected; assert a container resumed onto an already-terminal state does **not** double-write. |
| `RefuseCompletedGameTest` | Starting a container against a `COMPLETED` game exits non-zero with a message naming the status. |
| `HealthEndpointTest` | Reports mode/epoch/lastSeq; returns 200 with the database briefly down; returns 503 once fenced; the reachability probe is cached (N requests ⇒ ≤ 1 `SELECT 1` per second). |
| `GracefulShutdownTest` | SIGTERM-equivalent shutdown drains in-flight commands, leaves `status = 'ACTIVE'`, and closes the pool with no leaked connections. |
| `MemoryModeUnchangedTest` | With `SCBG_PERSISTENCE` unset, `ServerMain.start` touches no persistence class and behaves byte-for-byte as before. |

**Regression gate:** the full existing HTTP/SSE suite green with no database.

## Exit checklist

- [ ] `acquire` bumps the epoch atomically and refuses `COMPLETED`/`ABANDONED`/absent games.
- [ ] Two containers on one game cannot both write; the loser fails fast, visibly, and stops serving.
- [ ] `ServerMain` resumes from `SCBG_GAME_ID` or provisions a fresh game, with `MEMORY` unchanged.
- [ ] Completion is detected from the engine's own `GameOverFrame` — no re-derived win logic — and
      recorded idempotently.
- [ ] Fenced ⇒ **409** and container shutdown; transient persistence failure ⇒ **503** and keep serving.
- [ ] `/api/health` distinguishes liveness from readiness and caches its probe.
- [ ] Shutdown is graceful and bounded.
- [ ] The seat-token-changes-on-restart consequence is **documented**, not hidden.
- [ ] The [manager contract](../plan.md#7-the-manager-contract-what-p0p3-deliver) is true as written.

## Notes

- **Why a lease and not a lock?** An advisory lock is tied to a session; a container that hangs
  without dropping its TCP connection keeps the lock and blocks its own replacement. A monotonic
  epoch checked on every write has no liveness requirement at all — the stale writer discovers it
  is stale the moment it tries to matter, and never before it needs to.
- **Why no heartbeat?** Nothing needs one. The epoch check rides along on the write the container
  was going to do anyway. A heartbeat would add a failure mode (heartbeat succeeds, writes fail) for
  no benefit.
- **The manager is still out of scope.** This phase makes the contract true from the server side.
  Do not build session scheduling, container orchestration, or matchmaking here.

---

## As implemented (P3 — not started)

_Record here when the phase closes._
