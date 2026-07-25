# P2 — Event archive + bounded backfill

> Phase 2 of the [persistence plan](../plan.md). Depends on P1.
> Can be built **in parallel with [P3](p3-lifecycle-and-fencing.md)** — the two touch disjoint files.

## Goal

Persist the emitted events alongside their command, transactionally, so a finished game can be
replayed **without an engine at all**. This is the phase that delivers the actual ask: today's
commands-only journal cannot reproduce an old game, because re-derivation throws the moment the
current reducer refuses a recorded command
([plan.md §2](../plan.md#2-why-this-is-more-than-a-driver-swap-replay--re-derivation)).

Two supporting jobs land with it: extending the drift alarm to cover raw `Event` (without which a
future engine event becomes a *runtime* persistence failure mid-game), and bounding the in-memory
entry list that ch. 6 already flags as a known limit.

## Depends on / unblocks

- **Depends on:** P1 (`PostgresJournal.append` is the method being extended).
- **Unblocks:** P4 (there is nothing to replay until this ships).
- **Parallel-safe with P3:** P2 owns `PostgresJournal.append`, `OutboundJson`/`CodecContractTest`,
  and `InMemoryJournal`/`DurableJournal`'s entry list. P3 owns `ServerMain`, `bootstrap/`, and a
  new `GameRegistry`. The only shared artifact is the `game` table, whose DDL is frozen in P0.

## Engine surface touched

`Event` (the raw sealed hierarchy) and `Event.getPermittedSubclasses()` for the extended contract
test. `EventRedactor` is **not** used here — P2 stores raw events; redaction stays where it is.

---

## Tasks

### 1. Extend the drift alarm to raw `Event` — **do this first**

`CodecContractTest` currently reflects `RedactedEvent`, `Rejection`, and `PlayerView` and asserts
`OutboundJson` can serialize every permitted subtype. It does **not** cover `Event`. P2 makes
`OutboundJson` serialize raw `Event`s on the hot path, so an event variant carrying an id shape
`IdCodec` does not know becomes a mid-game write failure rather than a build failure.

Add to `CodecContractTest`, reusing the existing recursive shape check:

```java
@Test
void outboundJsonCanSerializeEveryRawEventVariant() {
    // Same reflection + recursive component walk the RedactedEvent case already does,
    // over Event.getPermittedSubclasses(). A gap fails the build naming the variant.
}
```

**Ship this before task 2.** If the alarm finds a variant `OutboundJson` cannot handle, that is a
codec task that must be fixed before any event is written, not discovered later from a production
stack trace.

> Expected outcome: it passes immediately, because the outbound serializer is generic over record
> components and `RedactedEvent` already exercises the same machinery. If it does *not* pass, the
> finding belongs in the "As implemented" note — it is exactly the kind of thing this plan cannot
> predict from the outside.

### 2. `PostgresJournal.append` — write entry + events in one transaction

Extend P1's append to [`../schema.md §4.2`](../schema.md#42-append-with-events-p2--one-transaction):

```java
db.inTransaction(conn -> {
    // 1. the conditional idempotent entry insert from schema.md §4.1
    // 2. batched INSERT INTO game_event (game_id, seq, entry_first_seq, event) VALUES …
    // 3. UPDATE game SET last_seq = ? WHERE id = ? AND epoch = ?
});
```

Requirements:

- **One transaction.** An entry without its events, or events without their entry, is a
  half-written record. The foreign key makes the second impossible; the transaction makes the
  first impossible too.
- **Batch the event inserts.** A cascade can emit a dozen events (obstruction, a battle step);
  a dozen round trips per command is the difference between a 2 ms and a 30 ms commit. Use
  `addBatch`/`executeBatch` or a multi-row `VALUES`.
- **`seq = firstSeq + i`**, matching exactly what `GameHost.fanOut` assigns. This must not be
  re-derived independently — an off-by-one here silently desynchronizes the archive from the live
  feed.
- **Idempotency extends to the events.** The retry path in P1 concludes "a previous attempt
  committed" by finding the identical entry row. Since the entry and its events commit atomically,
  finding the entry means the events are there too — but add `ON CONFLICT (game_id, seq) DO
  NOTHING` on the event insert anyway, so a retry is safe even if the transaction boundary is ever
  loosened by a later change.
- Keep encoding on the writer thread (P1's reasoning), but encode **once**: the same `JsonNode`
  list feeds the insert.

### 3. Bound the in-memory entry list (ch. 6 known limit, plan hurdle 4)

Every `Journal` implementation keeps an unbounded in-memory `Entry` list to serve `entriesFrom`
for SSE backfill (ch. 5). It grows with game length and is never trimmed.

It **cannot** be replaced by a database query: reconstructing typed `Event`s from
`game_event.event` needs an inbound event decoder, and `OutboundJson` is encode-only
([plan.md hurdle 5](../plan.md#4-hurdles-and-which-phase-clears-each)). Building a 70-variant
decoder is out of proportion to the problem.

Instead, bound it:

- Introduce `host/RetainedEntries.java` — a fixed-capacity ring over `Journal.Entry`, retaining the
  most recent entries covering at least `SseChannel.DEFAULT_RETENTION_WINDOW` events (default
  10 000). Capacity is a constructor parameter.
- `InMemoryJournal`, `DurableJournal`, and `PostgresJournal` all use it in place of their
  `CopyOnWriteArrayList`.
- `entriesFrom(seq)` returns what it retains. A caller asking for a `seq` older than the ring is
  **already handled** by ch. 5's existing behavior: `SseChannel` compares `watermark - lastSeen`
  against the retention window and emits `bootstrap-required`. Confirm the two limits are derived
  from one constant so they cannot drift apart — that is the actual bug risk here.
- Must remain safe for concurrent readers (arbitrary threads read `entriesFrom` while the single
  writer appends), so keep copy-on-write semantics or use an explicit lock. Do not hand a caller a
  view that the writer can mutate underneath it.

> This changes behavior for a reconnect further behind than the window: it now re-bootstraps
> instead of being backfilled. That is the documented, intended policy (ch. 5: "the window is a
> tuning knob, not a correctness boundary"), and the worst case is always "re-bootstrap from
> `viewFor`". Say so in the "As implemented" note so it is not later mistaken for a regression.

### 4. Enforce the raw-event read ban (plan hurdle 7)

`game_event` holds **un-redacted** events — every hidden hand, every face-down card. The
redact-before-serialize rule (§4.1, ch. 3) has to be extended structurally, not by convention.

Add to `ArchitectureTest`:

```java
@ArchTest
static final ArchRule rawEventStorageIsNotReachableFromSeatFacingCode =
    noClasses().that().resideInAnyPackage("scboardgame.server.http..", "scboardgame.server.stream..")
        .should().dependOnClassesThat().haveSimpleNameEndingWith("EventArchive")
        .because("game_event holds raw, un-redacted events; no seat-facing handler may read it. "
               + "The only reader is the P4 replay path, which serves completed games only.");
```

…which requires task 5's reader to be a named type so the rule has something to bind to. Prove the
ban bites, as with P0's JDBC rule.

### 5. `persistence/EventArchive.java` — the read side

The only class that reads `game_event`. P2 delivers the reader; [P4](p4-replay-api.md) delivers the
HTTP surface over it.

```java
public final class EventArchive {
    /** Raw stored event envelopes for [fromSeq, toSeq], ordered. Full-information —
        callers are responsible for the access-control decision. */
    public List<StoredEvent> range(UUID gameId, long fromSeq, long toSeq, int limit);

    public long maxSeq(UUID gameId);

    public record StoredEvent(long seq, long entryFirstSeq, JsonNode event) {}
}
```

Give the class a javadoc that states plainly what it hands out and who may call it. This is the
one place in the server where a full-information game record is materialized; it should read like
it knows that.

### 6. Snapshot writing (optional — measure first)

The `game_snapshot` table exists from P0. **Do not implement snapshot writing until you have
measured the fold.** A 3000-command game folds in a few thousand `engine.reduce` calls; if that is
under a second, snapshots are pure complexity and their staleness hazard buys nothing.

If measurement says otherwise:
- Write at **phase boundaries** (`GameStatus.of(state)` phase transitions) — a natural cadence that
  also gives a replay UI seekable chapter marks.
- Reuse `JournalFold.fromSnapshot` from P1; discard any snapshot whose `engine_version` differs
  from `BuildInfo`.
- The invariant is unchanged and non-negotiable: **a snapshot can only ever save work, never change
  the answer, and never fail a load.**

Record the measurement in the "As implemented" note either way — "we measured X ms and skipped it"
is a result, not an omission.

---

## Tests to write

| Test | Asserts |
|---|---|
| `CodecContractTest` (extended) | `OutboundJson` serializes **every** `Event` permitted subtype. Fails the build naming the variant on a gap. Verify it bites by temporarily removing a variant from the reflected set. |
| `EventArchiveTest` (Testcontainers) | After driving a game: `count(game_event) == sum(game_entry.event_count)`; seqs are gap-free from 1 to `last_seq`; every `entry_first_seq` resolves to a real entry; each event's stored JSON equals `OutboundJson.encode` of the event `reduce` emitted. |
| `AppendAtomicityTest` | A failure injected between the entry insert and the event insert leaves **neither** committed. A retry after an ambiguous commit leaves exactly one entry and its exact event set — no duplicates. |
| `EventSeqAlignmentTest` | The `seq` values in `game_event` match, one for one, the seqs `GameHost.fanOut` delivered to a subscriber over the same commands. This is the test that catches an off-by-one between the archive and the live feed. |
| `RetainedEntriesTest` | The ring retains at least the retention window; `entriesFrom` past the ring returns only what is retained; concurrent read-while-append never observes a torn or mutating list. |
| `SseReconnectTest` (extended) | A reconnect *within* the window is still backfilled exactly as before (no regression); a reconnect *beyond* it receives `bootstrap-required` and the documented re-bootstrap contract. |
| `ArchitectureTest` (extended) | No `http/` or `stream/` class depends on `EventArchive`. Proven to bite. |
| `ReplayWithoutEngineTest` | **The phase's headline proof.** Read a completed game's `game_event` rows and reconstruct the full ordered event stream *without calling `Engine.reduce` once* — assert it matches what the live game emitted. This is the property the whole plan exists for. |

**Regression gate:** existing suite green with no database; `SseChannelTest`/`SseReconnectTest`
unchanged in behavior for in-window reconnects.

## Exit checklist

- [ ] The drift alarm covers raw `Event`, and shipped **before** any event was written.
- [ ] Entry + events + `last_seq` commit in one transaction; event inserts are batched.
- [ ] Stored event seqs align exactly with what the live fan-out delivered.
- [ ] A completed game's event stream can be reconstructed **with no engine call at all**.
- [ ] The in-memory entry list is bounded, and its bound is derived from the same constant as the
      SSE retention window.
- [ ] `EventArchive` is the only reader of `game_event`, enforced by ArchUnit and proven to bite.
- [ ] Snapshot decision recorded — implemented, or measured and consciously skipped.
- [ ] Existing suite green with no database.

## Notes

- **Why raw and not per-seat redacted?** One record redacts N ways on read, and post-game
  everything is revealed anyway, so the archive's natural form is full information. The cost is
  that mid-game *redacted* replay is not available without an event decoder. That trade is
  [decision 5](../plan.md#6-decisions-made-up-front), and the documented escape hatch — store one
  pre-redacted event JSON per seat alongside the raw one, N× storage, zero decode — stays
  available. Do not build it speculatively.
- **Why store events at all when the commands re-fold?** Because they only re-fold under a
  compatible engine, and this engine deletes and reshapes commands at nearly every milestone
  (M7.3's battle stub, `BattleShortCircuited`, `BuildUnit.destroys`, `MOBILIZE`'s semantics). The
  stored events are what make a game from today watchable in a year.
- **The corpus becomes a regression suite.** Once events are archived, re-folding an old game under
  a new engine and diffing re-derived events against stored ones is a golden-replay test over every
  real game ever played. That harness is [P4](p4-replay-api.md) task 5 — it is the highest-value
  thing this plan unlocks for a project with 216 rules under continuous revision.

---

## As implemented (P2 — not started)

_Record here when the phase closes — including the fold-timing measurement from task 6 and whether
the extended drift alarm found anything._
