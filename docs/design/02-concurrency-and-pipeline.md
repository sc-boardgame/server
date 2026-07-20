# 2. Concurrency & the command pipeline

> Package: `scboardgame.server.host`. Key types: `GameHost`, `Journal`/`InMemoryJournal`,
> `Subscriber`, `GameStatus`, `GameHostRegistry`.

This is the load-bearing subsystem. The engine guarantees determinism *only if* commands are applied
in one total order against one authoritative state. Getting that ordering — plus global event
sequence numbers, the journal append, and the subscriber fan-out — to happen in exactly one place is
the concurrency decision everything else rests on.

## `GameHost` — the one stateful object

`GameHost` is the only object in the server that mutates. It holds:

- the immutable `Catalog` (fixed for the process's life) and the `Engine` (`new EngineImpl(catalog)`,
  itself stateless);
- `AtomicReference<Committed> current` — the one authoritative state, bundled with its watermark
  (see below);
- the append-only `Journal`;
- an `AtomicLong nextSeq` — the global event sequence counter;
- a `CopyOnWriteArrayList<Subscriber>` — the connected per-player event sinks.

Everything else in the server is stateless request handling over a `GameHost`.

## Single-writer, many-reader

The engine's purity + `GameState` immutability make the cheapest correct concurrency model fall right
out:

- **Writes go through one single-threaded `ExecutorService`** (thread name `game-host-writer`). Only
  one `reduce` runs at a time. This is the *only* place `current` is written, the *only* place a
  global `seq` is assigned, the *only* place the journal is appended, and the *only* place a raw
  `Event` becomes a `RedactedEvent` (fan-out). `submit` enqueues onto this writer and blocks for the
  result.
- **Reads are lock-free.** `viewFor`, `legalCommands`, `status`, and the reconnect watermark each take
  one `current.get()` (a single volatile read of an immutable snapshot) and compute on the *calling*
  thread — never behind the writer. Because `GameState` never mutates, a reader can never observe a
  torn state; at worst it sees a slightly stale-but-consistent snapshot, which for a
  bootstrap/legal-move query is fine.

Reads are deliberately kept off the write executor so a slow bootstrap (`viewFor` can be
comparatively expensive) can never stall command processing.

## The writer body, step by step

For each submitted `(actor, command)`, on the writer thread:

```
state = current.get().state()
result = engine.reduce(state, command)
switch result:
  Refused(rejection) -> return Refused(rejection)          // touches NOTHING: not current, not nextSeq, not the journal
  Reduced(next, events) ->
    firstSeq = nextSeq.getAndAdd(events.size())            // a contiguous seq run, assigned atomically
    journal.append(firstSeq, command, events)
    current.set(new Committed(next, firstSeq + events.size() - 1))   // sole writer of current; state + watermark together
    fanOut(firstSeq, events, actor)                        // redact per subscriber, enqueue
    return Accepted(firstSeq, caller's own redacted events)
```

Three invariants this encodes:

- **A multi-event batch gets a contiguous `seq` run**, assigned in one `getAndAdd`. One `reduce` can
  emit several events (an obstruction cascade, `OrderReturned` + `ExecutionTurnAdvanced`, …); their
  seqs are never interleaved with another command's.
- **A refusal is a no-op.** `current`, `nextSeq`, and the journal are untouched; the caller gets the
  typed `Rejection` (which carries its governing `RuleId`).
- **`current` is published exactly once per commit**, and the publish carries both the new state and
  the highest seq now reflected in it (the `Committed` record — see next).

## The `Committed` bundle (atomic state + watermark)

`current` is an `AtomicReference<Committed>` where `record Committed(GameState state, long lastSeq)`.
Bundling the state with its highest-applied `seq` behind one reference means a reader gets a
`(state, watermark)` pair that came from the *same* commit in a single `current.get()` — never a
watermark read a moment after (or before) the state it labels. This is what lets `GET /api/view`
hand a reconnecting client a snapshot and a resume point that can't gap or duplicate
(see [ch. 5](05-observe-and-reconnect.md)). `GameHost.watermark()` and
`viewWithWatermark(PlayerId) → ViewSnapshot(view, watermark)` both read it once.

## Fan-out — the single redaction site

After `current.set`, the writer redacts the batch **once per subscriber** for that subscriber's
viewer (`EventRedactor.redact(event, subscriber.viewer())`) and enqueues `(seq, redactedEvent)`. The
caller's own return value is the same redaction computed for `actor` (reused if `actor` is also
subscribed). **This is the only place a raw `Event` becomes a `RedactedEvent`; no raw `Event` ever
escapes `GameHost`** — the structural half of "redact before serialize" (ch. 3).

## `Subscriber`

A transport-agnostic per-connection sink: the viewer `PlayerId`, a bounded queue (default capacity
4096), a non-blocking `deliver(seq, event)` that sets a sticky `overflowed()` flag if the queue is
full (rather than blocking the writer), and a blocking `take()` for the consumer. The SSE transport
(ch. 5) plugs into this; S1 tests use it directly. The overflow flag is how a slow consumer is
detected without ever stalling the writer.

## `Journal`

An append-only log seeded with `{players, ruleset, seed}` (a `Journal.Seed`) so the whole game —
Setup shuffles included — re-folds from `GameState.newGame` + the recorded commands. `InMemoryJournal`
is the S1 default; `DurableJournal` (ch. 6) backs the same interface with a file. Entries are
`Entry(long firstSeq, Command command, List<Event> events)`; `entriesFrom(long seq)` feeds the
reconnect backfill (ch. 5).

## `GameStatus`

A pure derived read: `GameStatus.of(GameState) → (int round, Phase, Optional<PlayerId> currentPlayer)`,
computed from `flow.stack()`. **Index convention (verified against the engine appliers):** the stack
is a `PVector<Frame>` where sub-frames are *prepended*, so **index 0 is the active/top frame** (→
current player) and **the last element is the phase-establishing root frame** (→ phase). Nothing is
stored; every call recomputes off the current snapshot.

## `GameHostRegistry`

An `AtomicReference<Session>` wrapping the live `(GameHost, Seats, players, ruleset, gameId)`. It
exists so `POST /admin/bootstrap` (ch. 6) can hot-replace the whole game without a process restart.
`CommandHandler`/`ReadHandlers` resolve the registry fresh on every request, so a bootstrap swap is
visible to the very next one.

### Known limit

`ViewHandler` and `SseChannel` capture the startup game directly and are **not** registry-aware yet,
so after a `/admin/bootstrap` hot-replace, `GET /api/view` and the SSE feed keep observing the game
that was live at startup until the process restarts. This is fine for the normal one-game-per-process
flow (provision once at startup) and is a documented, isolated follow-up.

## Why this is correct (and tested)

- **Total order:** one writer thread ⇒ one interleaving of `reduce` calls ⇒ one seq order. The
  concurrency test hammers the writer from N threads and asserts the journal's seqs form one gap-free
  total order and that folding the journal reproduces `current`.
- **No torn reads:** immutability ⇒ a reader either sees the state before or after a commit, never
  mid-commit. The read-consistency test interleaves reads with writes and asserts this.
- **Atomic watermark:** the view-watermark test hammers reads vs. writes and asserts the returned view
  always equals folding the journal to exactly the returned watermark.

See [ch. 10](10-testing.md) for the full test inventory.
