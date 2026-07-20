# 6. Persistence & durability

> Package: `scboardgame.server.host` (`Journal`, `InMemoryJournal`, `DurableJournal`, `GameSnapshot`)
> and `scboardgame.server.bootstrap` (`Bootstrap`, `AdminHandlers`).

The engine's own persistence is deferred (its `persistence` package is an empty placeholder), so the
server implements durability **externally** — cheaply, because it already has the two ingredients the
engine's persistence design calls for: a command journal and cheap immutable snapshots.

## The core principle: the journal is truth, seeded from three numbers

The durable source of truth is the **append-only command journal**, and its seed record is just
`{players, ruleset, seed}` — not a serialized game state. Because `GameState.newGame(players, ruleset,
seed)` is a deterministic pure factory and Setup is command-driven, the *entire* game — Setup shuffles
included — re-folds from `newGame(...)` + the recorded command log, with nothing baked in.

This is strictly better than seeding from a serialized `GameState`, which would freeze a then-current
`serialVersionUID` and Setup's RNG outcomes into the durable record. A journal seeded from three
numbers survives an engine bug-fix: replay the commands through the *fixed* reducer and the corrected
history re-derives. **Do not "optimize" the seed back into a baked snapshot** — the code comments say
so for a reason.

## `Journal` interface

```
append(long firstSeq, Command command, List<Event> events)
entriesFrom(long seq) -> List<Entry>          // Entry(firstSeq, command, events); feeds reconnect backfill (ch. 5)
size() -> int
seed() -> Seed                                 // Seed(PVector<PlayerId> players, Ruleset ruleset, long seed)
```

`InMemoryJournal` is the S1 default. `DurableJournal` backs the same interface with a file.

## `DurableJournal` — the file format

An append-only **JSONL** file:

- **Line 1 — the header:** `{"apiVersion":1,"players":[…],"ruleset":{…},"seed":…}` — the re-foldable
  seed, never a serialized fixture.
- **Each subsequent line — one committed record:** `{"firstSeq":N,"eventCount":M,"command":{…via
  CommandCodec…}}`.

**Events are never stored.** They are re-derived on load by replaying the command through
`Engine.reduce`. `eventCount` is kept only so a snapshot fold-shortcut can locate entry boundaries
without running `reduce`. The in-memory entry list (with events) is still maintained, so S5's
`entriesFrom` reconnect backfill (ch. 5) works exactly as with `InMemoryJournal`.

`append` **`fsync`s** (`FileDescriptor.sync()`) before returning, so a crash loses nothing already
committed — the commit only reaches the caller once it's durable.

## Fold-on-load (no double-append, correct seq resume)

`DurableJournal.load(Path, [Optional<GameSnapshot>], Engine) → Loaded(state, journal, nextSeq)`:

- Reads the header, `newGame(seed)`, and replays every recorded command through `engine.reduce`
  **directly — never `GameHost.submit`** — so replay never re-enters the writer or re-appends to the
  file. This is the key to "no double-append."
- Rebuilds the in-memory entries and computes the final state and next seq.
- `GameHost` then resumes its `nextSeq`/watermark from the journal it's handed (derived from the last
  entry: `firstSeq + events.size() - 1`, or 0/1 if empty) rather than restarting at 1. For an empty
  journal this is behaviorally identical to a fresh start.

## Snapshots are a pure cache

`GameSnapshot` is a `record(long watermark, GameState state) implements Serializable`, written via
`ObjectOutputStream` + fsync and read back via an `Optional` (any read failure is a cache miss, never
a hard error). Because `GameState` is `Serializable`, a snapshot is a valid fold-shortcut: on load,
start from `snapshot.state()` and replay only the journal *tail* after `snapshot.watermark()`.

**But the journal always wins.** The snapshot shortcut is used only when its watermark aligns exactly
with a real entry boundary in the file; otherwise (absent, unreadable, or misaligned) the loader
silently falls back to a full fold from `newGame`. The invariant, enforced by a
deliberately-stale-snapshot test: *a snapshot can only ever save work, never change the answer, and
never fail the load.* This matches the durability stance — snapshots are cache, the log is truth — and
its warning about baked-in shuffle outcomes.

## Provisioning — `Bootstrap` and the admin seam

`Bootstrap.twoPlayerBaseGame(long seed) → Provisioned(GameState state, Ruleset ruleset, long seed,
List<PlayerId> seats)` builds a fresh game via `newGame` with a hardcoded two-player base-game roster
(`player1`, `player2`; `new Ruleset(false, empty)`). This is the seam both `ServerMain` startup and
`POST /admin/bootstrap` drive.

`AdminHandlers` (admin-gated, ch. 7) exposes:

- **`POST /admin/bootstrap`** — the manager seam. Body `{players, ruleset, seed}` → `newGame`, mints
  seats, and returns them: `{"apiVersion":1,"gameId":…,"players":[…],"seats":[{"player":…,"token":…}]}`.
  Optionally `journalFile` (to persist), or `resumeJournalFile`/`resumeSnapshotFile` (to fold an
  existing game). It hot-replaces the live game via `GameHostRegistry` (ch. 2) with no restart.
- **`POST /admin/snapshot`** — ops convenience. Body `{"file":…}` → writes a `GameSnapshot` and returns
  `{"apiVersion":1,"watermark":…,"file":…}`.

## Restart recovery, proven

The durability proof is the journal-replay test: drive a game, record the journal, fold it from
`newGame` through `reduce`, and assert it reproduces the live `current` exactly. The restart-recovery
test goes further: provision → play → construct a *new* `GameHost` from the persisted file → assert the
rebuilt state equals the pre-restart state and the seq counter resumes correctly. See
[ch. 10](10-testing.md).

## Relationship to the engine's future persistence

This deliberately mirrors what the engine will eventually do internally (its M11 persistence upgrade).
The server owning durability externally is correct for the first version; the two can converge later.

## Known limits

- The in-memory entry list is never trimmed, so the reconnect backfill scan and memory grow with game
  length. Fine for one game; a seq-indexed lookup and a trimming policy (with a snapshot behind it) are
  the natural follow-ups.
- The retention window (ch. 5) is a policy knob on top of the journal, not a durability boundary.
