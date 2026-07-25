# 2. Concurrency & the command pipeline

> Package: `scboardgame.server.host`. Key types: `GameHost`, `Journal`/`InMemoryJournal`,
> `Subscriber`, `GameStatus`, `GameHostRegistry`. (Persistence's `DurableJournal`/`PostgresJournal` —
> the other two `Journal` implementations — are ch. 6.)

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
    try:
      journal.append(firstSeq, command, events)
    catch RuntimeException e:
      nextSeq.addAndGet(-events.size())                    // un-burn the range — see below
      return Unavailable(reason, fenced)                   // current, nextSeq, journal all still untouched
    current.set(new Committed(next, firstSeq + events.size() - 1))   // sole writer of current; state + watermark together
    fanOut(firstSeq, events, actor)                        // redact per subscriber, enqueue
    notifyCommitListeners(current.get())                   // onCommit seam (persistence P2 task 8)
    return Accepted(firstSeq, caller's own redacted events)
```

Four invariants this encodes:

- **A multi-event batch gets a contiguous `seq` run**, assigned in one `getAndAdd`. One `reduce` can
  emit several events (an obstruction cascade, `OrderReturned` + `ExecutionTurnAdvanced`, …); their
  seqs are never interleaved with another command's.
- **A refusal is a no-op.** `current`, `nextSeq`, and the journal are untouched; the caller gets the
  typed `Rejection` (which carries its governing `RuleId`).
- **A failed append is *also* a no-op** (persistence/plan.md P2 task 6, the fix for the
  burned-seq-range hazard). `nextSeq` is necessarily incremented *before* `append` runs — `append`
  needs to know its own `firstSeq` for the insert to be idempotent (ch. 6) — so a throwing `append`
  explicitly un-burns that range with `nextSeq.addAndGet(-events.size())` before surfacing
  `SubmitResult.Unavailable(reason, fenced)` to the caller (never `Refused`: the command was legal,
  only durability failed, and the caller may safely retry the identical command).
- **`current` is published exactly once per commit**, and the publish carries both the new state and
  the highest seq now reflected in it (the `Committed` record — see next).

**The rollback's correctness rests entirely on one property: `Journal.append` must be definitive.**
It must never return or throw leaving "did it commit?" unanswered — either the batch is durable on
return, or it is *known* not to be durable when it throws. If an implementation could throw over a
batch that actually committed, this rollback would hand the same seq to the next command while the
first is durable, forking the total order `GameHostConcurrencyTest` and SSE resume both depend on
never happening. A local `fsync` (`DurableJournal`) gives this for free; a network-backed journal
does not — `persistence.PostgresJournal` had exactly this hole (a lease-revocation race after an
acknowledged-but-lost commit) until an adversarial review round found and closed it. The fix's
regression tests now run against real PostgreSQL 17 and pass (ch. 6, ch. 10), which is genuine
evidence the fix behaves correctly under a constructed reproduction of the failure — but the
interleaving itself (a lost commit acknowledgement racing a lease revocation) is not one a test
suite reliably forces to occur on its own, so treat it as verified-under-simulation rather than
proven impossible in the field (ch. 6 has the precise statement). **This rollback is only as sound
as the weakest `Journal.append` in the codebase.**

## `SubmitResult` — three outcomes, not two

`GameHost.SubmitResult` is `sealed … permits Accepted, Refused, Unavailable`:

- **`Accepted(firstSeq, callerEvents)`** — committed; the caller's own redacted batch.
- **`Refused(rejection)`** — illegal per the engine; carries the governing `RuleId`. Maps to HTTP
  422 (ch. 4).
- **`Unavailable(reason, fenced)`** (persistence P2 task 7) — legal and reduced, but could not be
  made durable; nothing was committed. `fenced = true` means another writer owns this game (ch. 6's
  epoch fencing) — fatal, non-retryable, and this process must stop serving the game; `fenced =
  false` is a transient durability failure the very next command may well survive. Collapsing this
  into `Refused` would tell a client its legal move was against the rules, which is both false and
  unactionable — `http.CommandHandler` maps it to 503 (transient) or 409 (fenced), never to 422
  (ch. 4). Being `sealed` means every exhaustive `switch` over `SubmitResult` became a compile error
  the moment this variant was added, forcing every call site to decide what to do with an undurable
  command rather than silently falling through a `default`.

## The `onCommit` listener seam

`GameHost.onCommit(Consumer<Committed> listener)` (persistence P2 task 8) registers a listener
invoked **on the writer thread, immediately after each commit publishes**, with the `Committed` the
commit produced. The seam exists so bookkeeping that must react to committed state — persistence's
`CompletionRecorder`, which stamps a game's `status = 'COMPLETED'` once `GameStatus.of(state)`
reaches `Phase.GAME_OVER` (ch. 6) — can live entirely in `persistence` without `host` ever importing
it: `host` stays free of any persistence dependency, which is what the ArchUnit JDBC-confinement
rule (ch. 9) requires. A listener must not block (it runs on the single writer) and must not throw —
a throwing listener is caught and logged (`notifyCommitListeners`), never propagated, because
bookkeeping must never take down a game that has already committed.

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
is the default (`SCBG_PERSISTENCE=memory`); `DurableJournal` (a local file) and `PostgresJournal`
(a central database) are the other two implementations behind the same interface (ch. 6). Entries
are `Entry(long firstSeq, Command command, List<Event> events)`; `entriesFrom(long seq)` feeds the
reconnect backfill (ch. 5) identically regardless of backend. `Journal.append`'s contract —
`Fenced`-markable, and required to be *definitive* — is what the seq-rollback above depends on; see
ch. 6 for the full contract and the precise, narrower sense in which `PostgresJournal`'s
definitiveness fix is verified (under a constructed reproduction of its one known failure mode)
rather than proven for every conceivable interleaving.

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
