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

- [ ] `GET /api/view` returns a redacted `PlayerView` + a resume `seq` watermark.
- [ ] Drop + `Last-Event-ID` resume delivers exactly the missed events, in order, none duplicated.
- [ ] Past-window reconnect signals re-bootstrap and resumes cleanly from the view watermark.
- [ ] `PlayerView` is correctly per-seat redacted.

## Notes

- Prefer **re-redacting from the journal** over caching per-viewer redacted history: the journal is
  the durable truth (S6), redaction is cheap and deterministic, and it avoids N copies of history.
- The bootstrap/steady-state split is exactly the engine's §6 design: `viewFor` = bootstrap/reconnect,
  events = steady state. Don't blur them (no polling `viewFor` per command).
