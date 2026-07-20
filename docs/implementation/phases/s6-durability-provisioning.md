# S6 — Durability + provisioning hardening

> Phase 6 of the [server implementation plan](../plan.md). Depends on S1–S5.
> The last phase of the first version.

## Goal

Graduate bootstrap and persistence from "good enough to demo" to the
[architecture §7](../../architecture.md#7-persistence--durability) hybrid, and give the future
manager a clean provisioning seam. The durable source of truth is the **command journal**, seeded
from `{players, ruleset, seed}` so the whole game — Setup shuffles included — re-folds from
`GameState.newGame` + the log, with nothing baked in.

## Depends on / unblocks

- **Depends on:** S1 (journal seam + `Bootstrap`), S5 (retention window).
- **Unblocks:** nothing in the first version; this is the durability/ops cap. Later engine M11
  (persistence upgrade) can converge with this if desired.

## Engine surface touched

`GameState.newGame(players, ruleset, seed)` for re-fold, `Engine.reduce` for replay, `GameState`'s
`Serializable`-ness for optional snapshots. No new engine calls.

## Endpoints ([architecture §8](../../architecture.md#8-endpoint-surface-first-draft), lifecycle/admin)

| Method & path | Purpose | Notes |
|---|---|---|
| `POST /admin/bootstrap` | Provision the initial `GameState`: `{players, ruleset, seed}` → `GameState.newGame` (common case), or an uploaded serialized state / journal to resume | Admin-only; the seam the manager drives |
| `POST /admin/snapshot` | Force a durable `GameState` snapshot | Admin-only, ops convenience |

Deliberately **absent:** any endpoint creating/listing/destroying *other* games (manager's job), and
any endpoint returning un-redacted `GameState` to a normal seat. A raw-state debug dump, if ever
needed, is a *separate* admin-only, access-controlled endpoint — never `/api/view`.

## Tasks

1. **`host/DurableJournal.java`** — back S1's `Journal` interface with an append-only file: a header
   record `{players, ruleset, seed, apiVersion}` then one framed record per committed
   `(seq, Command)` (encode the command via S2's codec, or a compact form). Append on every commit,
   before the fan-out returns, so a crash loses at most nothing committed. Fold-on-load rebuilds
   `current` by `newGame(...)` then replaying each command through `Engine.reduce`.
2. **`bootstrap/AdminHandlers.java`** — `POST /admin/bootstrap` selects the source: build via
   `newGame` from `{players, ruleset, seed}` (default), or load a serialized state / fold a saved
   journal. Reuses S1's `Bootstrap` seam. `POST /admin/snapshot` writes a `GameState` snapshot.
3. **Snapshots as a pure cache** — periodically (or on `/admin/snapshot`) persist a serialized
   `GameState` as a fold-shortcut so a long journal needn't fully replay on restart. It is **never**
   the source of truth ([architecture §7](../../architecture.md#7-persistence--durability),
   [plan Hurdle 9](../plan.md#3-hurdles-and-which-milestone-clears-each)) — a snapshot freezes a
   `serialVersionUID` and Setup's RNG, so it can go stale across an engine change; the journal
   re-folds through the fixed reducer regardless.

## Tests to write

- **Journal replay (the durability proof):** record a journal by driving a game; fold it from
  `newGame` through `reduce`; assert it reproduces `current` exactly — the server-level analogue of
  the engine's golden replay tests.
- **Restart recovery:** provision → play Setup + a round → "restart" (new `GameHost` from the
  persisted journal); assert the rebuilt `current` equals the pre-restart `current` and the `seq`
  counter resumes correctly.
- **Snapshot round-trip:** force a snapshot, reload from it, assert equality with the live state; and
  assert the journal (not the snapshot) is used as truth when both exist.
- **Bootstrap from params:** `POST /admin/bootstrap` with `{players, ruleset, seed}` yields a game on
  `SetupFrame` that the S3 command flow accepts.

## Exit checklist

- [ ] The journal is seeded from `{players, ruleset, seed}` and re-folds through `newGame` + `reduce`.
- [ ] Restart rebuilds an identical `current` from the persisted journal.
- [ ] A forced snapshot round-trips and is treated as cache, never source of truth.
- [ ] `POST /admin/bootstrap` provisions a fresh game via `newGame`; `POST /admin/snapshot` works.
- [ ] The replay test is green.

## Notes

- Seeding the journal from three numbers (not a serialized fixture) is strictly better than snapshot
  seeding and is the recommended form now that engine M6's `newGame` exists — call it out so a future
  reader doesn't "optimize" it back into a baked snapshot.
- This deliberately mirrors what the engine will do internally at M11; the two can converge later, but
  the server owning durability externally is correct for the first version (the engine's `persistence`
  package is still an empty placeholder).

---

## As implemented (S6 — done)

Shipped in commit "S6: durability + provisioning — durable journal, admin bootstrap/snapshot".
`./gradlew build` green; **76 tests** (11 new), durability + concurrency stable across 5 reruns.
(Now **78** after engine M8 combat landed and the codec was extended — see the S2 note.)

- **`host/DurableJournal`** (implements `Journal`): append-only **JSONL** file. Line 1 is the header
  `{"apiVersion":1,"players":[…],"ruleset":{…},"seed":…}` — the re-foldable `{players, ruleset, seed}`
  seed, never a serialized fixture. Each later line is `{"firstSeq":N,"eventCount":M,"command":{…via
  CommandCodec…}}`. **Events are never stored** — re-derived by replaying the command through
  `Engine.reduce` on load (`eventCount` lets a snapshot shortcut find entry boundaries without running
  `reduce`). `append` `fsync`s (`FileDescriptor.sync()`) before returning. Keeps the entries in memory
  too, so S5's `entriesFrom` backfill still works.
- **`DurableJournal.load(Path, [Optional<GameSnapshot>], Engine) → Loaded(state, journal, nextSeq)`**
  folds `newGame(seed)` + every recorded command via `engine.reduce` **directly — never
  `GameHost.submit`**, so replay never re-enters the writer or re-appends (Hazard A). The optional
  snapshot is a pure fold-shortcut: used only when its watermark aligns with a real entry boundary;
  otherwise (absent/unreadable/misaligned) it silently falls back to a full fold. "A snapshot can only
  ever save work, never change the answer, and never fails the load" — journal-as-truth (Hazard B),
  proven by a deliberately-stale-snapshot test.
- **`host/GameSnapshot`** — `record(long watermark, GameState state) implements Serializable`, written
  via `ObjectOutputStream` + fsync, read via `Optional` (any read failure = cache miss, never a hard
  error).
- **`GameHost` seq-resume (Hazard A):** the constructor derives its starting `nextSeq`/watermark from
  the journal it's given (`lastEntry.firstSeq + events.size() - 1`, or 0/1 if empty) instead of
  hardcoding. Empty journal ⇒ behaviorally identical to before, so S1/S5 tests are unchanged and green.
- **Admin provisioning:** `bootstrap/AdminHandlers`, gated by a distinct **`X-Admin-Token`** header
  (constant-time compare; 401 on mismatch). `POST /admin/bootstrap` (body `{players, ruleset, seed}`,
  optional `journalFile` to persist, or `resumeJournalFile`/`resumeSnapshotFile` to fold an existing
  game) → `{"apiVersion":1,"gameId":…,"players":[…],"seats":[{"player":…,"token":…}]}` — the manager
  seam that hands a fresh game its seats. `POST /admin/snapshot` (body `{"file":…}`) →
  `{"apiVersion":1,"watermark":…,"file":…}`.
- **`host/GameHostRegistry`** (`AtomicReference<Session>`): `/admin/bootstrap` hot-replaces the live
  game with no restart; `CommandHandler`/`ReadHandlers` resolve it per request. `ServerMain` still
  pre-provisions eagerly at startup (zero regression); `Running` keeps its old accessor surface, plus
  `adminToken()`.
- **`codec/RulesetCodec`** — hand-written, because the generic `IdCodec`/Jackson decoder can't rebuild
  `Ruleset`'s `PSet<Variant>` from a plain set; used by both the journal header and bootstrap parsing.
- **Documented scope limit:** `ViewHandler`/`SseChannel` are **not** registry-aware yet, so after a
  `/admin/bootstrap` hot-replace, `GET /api/view` and SSE keep observing the game that was live at
  startup until the process restarts. Fine for the one-game-per-process model (normal flow provisions
  once at startup); flagged in `GameHostRegistry`'s javadoc as an isolated follow-up.
