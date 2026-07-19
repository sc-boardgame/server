# S5 — Bootstrap/reconnect: `GET /api/view` + `Last-Event-ID` resume

> Phase 5 of the [server implementation plan](../plan.md). Depends on S1–S4.

## Goal

A client with no history bootstraps from a snapshot, and a dropped client resumes the live feed
exactly where it left off — leaning on the journal's replayability so catch-up is a tuning choice,
not a correctness one ([architecture §5.4](../../architecture.md#54-reconnection--catch-up--leaning-on-replayability)).

## Depends on / unblocks

- **Depends on:** S1 (journal, current), S2 (`PlayerView` serialization), S4 (the stream to resume).
- **Unblocks:** S6 (durability reuses the journal window).

## Engine surface touched

`Engine.viewFor(GameState, PlayerId)` → `PlayerView` (already redacted: `RedactedOrder`s, blanked
`Rng`, hidden hands as counts). The server serializes it via S2's `OutboundJson`.

## Tasks

1. **`http/ViewHandler.java`** — `GET /api/view`: resolve seat → `PlayerId`,
   `GameHost.viewFor(player)`, serialize the `PlayerView`, and include the **`seq` watermark** (the
   highest committed `seq` at snapshot time) so the client knows where to resume the stream.
   The watermark must be read atomically with the state the view is computed from.
2. **Resumption in `stream/SseChannel.java`** — on `GET /api/events` with a `Last-Event-ID: <seq>`
   header:
   - **within the retention window:** replay `(seq > lastSeen)` redacted events for this viewer from
     the retained window (the journal's raw events re-redacted for this seat, or a bounded
     in-memory redacted-history ring), then attach to the live feed with no gap or duplication.
   - **past the window / cold client:** respond so the client re-bootstraps — fetch `GET /api/view`,
     then resume the live feed from the snapshot's `seq` watermark.
3. **Retention window** — a bounded, configurable size (events or bytes). Worst case is always
   "re-bootstrap from `viewFor`", so this is a tuning knob, not a correctness boundary. Re-redacting
   from the journal (rather than storing per-viewer redacted history) keeps memory flat and reuses
   the durable truth.

## Tests to write

- **Exact catch-up:** subscribe, receive up to `seq=k`, drop, submit more commands, reconnect with
  `Last-Event-ID: k`; assert the client receives exactly `(k, ...]` in order, none duplicated, none
  missing, then continues live.
- **Window overflow:** drop, advance the game past the retention window, reconnect; assert the server
  signals re-bootstrap, `GET /api/view` returns a consistent snapshot + watermark `w`, and resuming
  from `w` yields no gap.
- **View consistency:** `viewFor` for a seat agrees with what that seat's event history already told
  it (the engine's bootstrap==folded-events invariant); the watermark matches the snapshot's state.
- **Per-viewer view redaction:** seat A's `PlayerView` shows A's hand in full and B's as counts, and
  vice-versa.

## Exit checklist

- [x] `GET /api/view` returns a redacted `PlayerView` + a resume `seq` watermark.
- [x] Drop + `Last-Event-ID` resume delivers exactly the missed events, in order, none duplicated.
- [x] Past-window reconnect signals re-bootstrap and resumes cleanly from the view watermark.
- [x] `PlayerView` is correctly per-seat redacted.

## Notes

- Prefer **re-redacting from the journal** over caching per-viewer redacted history: the journal is
  the durable truth (S6), redaction is cheap and deterministic, and it avoids N copies of history.
- The bootstrap/steady-state split is exactly the engine's §6 design: `viewFor` = bootstrap/reconnect,
  events = steady state. Don't blur them (no polling `viewFor` per command).

---

## As implemented (S5 — done)

`./gradlew build` green; 65 tests total (10 new: `GameHostViewWatermarkTest` ×3, `ViewHandlerTest`
×4, `SseReconnectTest` ×3). Every concurrency-sensitive test reran 5× with no flakiness observed.

- **Hazard A (`GameHost`):** `AtomicReference<GameState> current` became
  `AtomicReference<Committed> current`, `private record Committed(GameState state, long lastSeq)`
  (`lastSeq = 0` before any commit). The writer's `current.set(reduced.state())` became
  `current.set(new Committed(reduced.state(), firstSeq + events.size() - 1))` — the one extra field
  is published in the exact same `set` call that already existed, so no new race is introduced.
  Every existing read (`viewFor`, `legalCommands`, `status`, `currentState`) now unwraps
  `current.get().state()`; nothing about the single-writer/lock-free-reader shape changed. Two new
  reads: `GameHost.watermark() -> long` and `GameHost.viewWithWatermark(PlayerId) ->
  ViewSnapshot(PlayerView view, long watermark)`, both a single `current.get()`. The S1 concurrency
  (`GameHostConcurrencyTest`) and read-consistency (`GameHostReadConsistencyTest`) tests needed no
  changes at all and stayed green; a new `GameHostViewWatermarkTest` extends the same
  hammer-the-writer-while-reading pattern to `viewWithWatermark` itself, asserting the returned view
  always equals re-deriving `viewFor` from folding the journal up to exactly the returned watermark.
- **`GET /api/view`** (`http/ViewHandler.java`, registered in `ServerMain`): seat token →
  `GameHost.viewWithWatermark` → `OutboundJson.viewEnvelope(long seq, PlayerView view)` (a new
  overload alongside the existing 1-arg one, which `OutboundStabilityTest` still uses unchanged) →
  `{"apiVersion":1,"seq":<watermark>,"view":<PlayerView JSON>}`.
- **Hazard B (`stream/SseChannel`):** `handle` now always calls `host.subscribe(subscriber)` first,
  before parsing `Last-Event-ID` or reading anything else — the ordering the whole boundary proof
  leans on. No header → unchanged S4 behavior (live from now). Header present: read
  `host.watermark()` (strictly *after* subscribing), replay the journal for `(lastSeen, watermark]`
  re-redacted per-viewer via `EventRedactor.redact` (`backfill`), then drain the live subscriber
  with a `seq <= watermark` skip floor (`drainLive`) to de-dup the exact boundary race. One
  deliberate deviation from the phase doc's literal `entriesFrom(lastSeen + 1)` phrasing: `backfill`
  scans `entriesFrom(0)` (the whole journal) instead, because `Journal.entriesFrom` filters whole
  *entries* by `firstSeq`, and one multi-event batch can straddle a client's `lastSeen` (the SSE
  drain loop sends one event per message, so a connection can legitimately drop mid-batch);
  filtering entries by `firstSeq >= lastSeen + 1` would silently skip such a straddling batch's
  later events. Scanning the whole in-memory journal is cheap for a first draft; a seq-indexed
  lookup would be the natural follow-up if S6's durable journal ever makes this scan expensive.
- **Retention window:** `SseChannel` gained a 5th constructor param `retentionWindow` (events),
  defaulting to `DEFAULT_RETENTION_WINDOW = 10_000` via the existing 2/3/4-arg constructors
  (unchanged call sites in `ServerMain`/`SseChannelTest`). `missed = watermark - lastSeen >
  retentionWindow` triggers the past-window path — purely a policy knob, since `InMemoryJournal`
  never actually trims; a test shrinks it to 2 to force the path deterministically.
- **Re-bootstrap control signal:** a distinct SSE `event: bootstrap-required` frame (Javalin's
  `SseClient.sendEvent(String, Object)`, verified via bytecode inspection of `Emitter.class` to emit
  `event: <name>\n` ahead of `data: <line>\n` then a blank line — the same shape `sendData` uses for
  the default `message` event, just with an explicit name), carrying
  `OutboundJson.bootstrapRequiredEnvelope(long watermark) ->
  {"apiVersion":1,"watermark":<seq>}`, then the connection is closed. The client's contract: fetch
  `GET /api/view`, then reconnect with that fresh response's own `seq` as the next
  `Last-Event-ID` — never the `watermark` in the control frame directly (it's a lower bound, not a
  promise that nothing has committed since).
- **Tests:** `GameHostViewWatermarkTest` (Hazard A, quiescent + concurrent, plus per-seat hand
  redaction reusing the engine's `PlayerView` "own hand full / others as counts" contract);
  `ViewHandlerTest` (`GET /api/view` over real HTTP: 401s, watermark-matches-host-at-call-time,
  divergent per-seat redaction); `SseReconnectTest` (exact catch-up with no race, exact catch-up
  with a command racing the reconnect handshake itself, and the past-window/re-bootstrap/resume-
  from-view-watermark round trip) — all over real `java.net.http` sockets, no SSE library of our
  own, mirroring S4's `SseChannelTest` approach with a local Javalin harness (like that test's own
  `TwoPathHarness`) so the retention window can be shrunk for the window-overflow test.
