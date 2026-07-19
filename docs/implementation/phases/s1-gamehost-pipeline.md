# S1 — `GameHost` + the single-writer pipeline (no HTTP)

> Phase 1 of the [server implementation plan](../plan.md). **Critical path.** Depends on S0.
> This is the server's most important architectural validation — the equivalent of the engine's M2.

## Goal

Prove the authority pipeline end to end, **driven from a test, before any transport exists**: one
serialized writer applies commands in a single total order against one authoritative `GameState`,
assigns global event sequence numbers, appends to a journal, publishes the new state atomically,
and returns the caller's own redacted events — while reads run lock-free off the immutable current
state. If this is right, every endpoint above it is sound; if it's wrong, they're all unsound.

## Depends on / unblocks

- **Depends on:** S0 (package skeleton, engine on classpath, facade ban).
- **Unblocks:** S2 (codec has a pipeline to feed), S3 (HTTP wraps `GameHost.submit`).

## Engine surface touched (verified signatures — fixed, you interoperate with these)

```java
// engine (facade)
interface Engine {
    ReduceResult reduce(GameState state, Command command);
    PlayerView   viewFor(GameState state, PlayerId player);
    List<Command> legalCommands(GameState state, PlayerId player);
}
final class EngineImpl implements Engine { EngineImpl(Catalog catalog); }

sealed interface ReduceResult permits Reduced, Refused {
    record Reduced(GameState state, List<Event> events) implements ReduceResult {}
    record Refused(Rejection rejection)                  implements ReduceResult {}
}

// engine.state
record GameState(...) implements Serializable {
    static GameState newGame(PVector<PlayerId> players, Ruleset ruleset, long seed);
}
record PlayerId(String leader) implements Serializable {}
record Ruleset(boolean broodWar, PSet<Variant> variants) implements Serializable {}

// engine.view
final class EventRedactor { static RedactedEvent redact(Event event, PlayerId viewer); }

// engine.catalog
final class CatalogFixtures { static Catalog m1Stub(); }   // real base-game data (see S0)
```

Note: `Event` carries `Optional<Rng> rngAfter()` (default empty; overridden by events that consumed
randomness). The server persists whatever the event carries; it never calls the PRNG itself.

## Tasks

1. **`bootstrap/Bootstrap.java`.** A single method returning a fresh `GameState` and its seat set:
   `record Provisioned(GameState state, List<PlayerId> seats)`. For S1, build it from
   `GameState.newGame(players, ruleset, seed)` with a small hardcoded 2-player base-game config
   (`new Ruleset(false, HashTreePSet.empty())`, two `PlayerId`s). This is the same seam S6 later
   drives from `POST /admin/bootstrap`; keep the signature stable.
2. **`host/Journal.java`.** In-memory append-only log for S1:
   `record Entry(long firstSeq, Command command, List<Event> events)`; `append(...)`,
   `entriesFrom(long seq)`, `size()`. The seed record is `{players, ruleset, seed}` (so the log is
   re-foldable from `newGame`, [architecture §7](../../architecture.md#7-persistence--durability));
   store it alongside the entries. Durable-file backing is S6 — keep this behind the same interface.
3. **`host/Subscriber.java`.** Per-connection sink: the viewer `PlayerId`, a delivery cursor
   (`long lastDeliveredSeq`), and a bounded queue of `(seq, RedactedEvent)`. Transport-agnostic —
   S4's SSE plugs into it. For S1 a test double / in-memory list is enough.
4. **`host/GameHost.java`** — the one stateful object ([architecture §2.1](../../architecture.md#21-the-gamehost--the-single-stateful-object)):
   - fields: `final Catalog catalog`, `final Engine engine`, `final AtomicReference<GameState> current`,
     `final Journal journal`, `final AtomicLong nextSeq`, and a subscriber registry
     (`CopyOnWriteArrayList<Subscriber>` or similar).
   - **the single writer:** a single-threaded `ExecutorService` (or an actor mailbox). Every write
     goes through it, so exactly one `reduce` runs at a time. Public API:
     ```java
     sealed interface SubmitResult permits Accepted, Refused {}
     record Accepted(long firstSeq, List<RedactedEvent> callerEvents) implements SubmitResult {}
     record Refused(Rejection rejection) implements SubmitResult {}
     SubmitResult submit(PlayerId actor, Command command);   // enqueues onto the single writer, awaits result
     ```
     The writer body ([architecture §2.3](../../architecture.md#23-the-command-pipeline-end-to-end)):
     read `current`; `engine.reduce(current, command)`; on `Refused` return the rejection **without**
     touching state/seq/journal; on `Reduced(next, events)` — assign a contiguous seq run from
     `nextSeq`, `journal.append(firstSeq, command, events)`, `current.set(next)` (the only writer of
     `current`), then fan-out (task 5), then return the caller's own redacted events.
   - **reads (lock-free):** `viewFor(PlayerId)`, `legalCommands(PlayerId)`, `status()` each take one
     `current.get()` and compute against that immutable snapshot on the calling thread — no lock,
     never behind the write executor.
5. **Fan-out** (inside the writer, after `current.set`): for each registered subscriber `s`, for each
   event in the batch, `EventRedactor.redact(event, s.viewer())`, and enqueue `(seq, redacted)` to
   `s`. The caller's own return value is the same redaction for `actor`. **This is the only place an
   `Event` becomes a `RedactedEvent`; no raw `Event` escapes `GameHost`.**
6. **`host/GameStatus.java`** — a small derived read: round, phase, current player, computed from
   `current.get().flow()` (root frame → phase, head frame → current player;
   [architecture §8](../../architecture.md#8-endpoint-surface-first-draft)). Pure; no stored copy.

## Tests to write

- **Walking-skeleton drive test:** from `Bootstrap` (`newGame`), repeatedly pick a command from
  `engine.legalCommands(current, actor)` and `submit` it, driving through **Setup and one full
  no-combat round** back to a fresh `PlanningFrame`. Assert: every accepted command was in
  `legalCommands` and every offered command is accepted (the engine's own accept/offer invariant),
  and the flow stack ends where expected.
- **Ordering / concurrency test:** N threads submit concurrently; assert the journal's seqs form one
  gap-free total order, no event is lost or duplicated, and `current` transitions are consistent
  with the journal (fold the journal, compare to `current`).
- **Read-consistency test:** interleave `viewFor`/`status` reads with writes on other threads; assert
  a read never observes a torn/partial state (it either sees state before or after a given commit,
  never mid-commit).
- **Refusal path test:** submit an illegal command; assert `SubmitResult.Refused` carries the
  engine's `Rejection` (with its `RuleId`) and that `current`, `nextSeq`, and the journal are
  **unchanged**.
- **Serialization round-trip** of a mid-game `current` (`GameState` is `Serializable`) — a standing
  convention; cheap here and catches drift early.

## Exit checklist

- [ ] A test drives `newGame` → Setup → a full no-combat round entirely through `submit`.
- [ ] Concurrency test: single total `seq` order, no lost/dup events, reads never torn.
- [ ] Refused commands leave state/seq/journal untouched and return the typed `Rejection`.
- [ ] No raw `Event` escapes `GameHost` (fan-out and caller return are both `RedactedEvent`).
- [ ] `GameStatus` derives round/phase/turn purely from `flow.stack()`.

## Notes / gotchas

- **Do not** serialize anything to JSON yet — that's S2. S1 works entirely in engine types +
  `RedactedEvent`. Keeping the codec out of S1 keeps the concurrency proof clean.
- The `actor` argument to `submit` is *who is acting*; authorization (that `command.player() ==
  actor`) is an S3 concern, but pass `actor` through now so the seam exists.
- Reaching a *specific* mid-game state in a test: drive there via `legalCommands`+`submit` from
  `newGame` (always works). Only escalate to an engine `test-fixtures` artifact if that proves
  painful ([plan Hurdle 6](../plan.md#3-hurdles-and-which-milestone-clears-each)).
- The multi-event batch (one `reduce` emitting several events — e.g. an obstruction cascade, or
  `OrderReturned` + `ExecutionTurnAdvanced`) must get a **contiguous** seq run assigned atomically;
  don't interleave another command's seqs into the middle.
