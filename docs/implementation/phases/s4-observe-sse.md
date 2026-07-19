# S4 — The observe channel: SSE + per-subscriber redaction + `seq`

> Phase 4 of the [server implementation plan](../plan.md). Depends on S1, S2, S3.

## Goal

Connected clients receive the same redacted event deltas in the one global `seq` order, each
redacted for its own seat. Two seats legitimately see different projections of the same `seq`
([architecture §5](../../architecture.md#5-the-observe-channel--event-streaming-ordering-resumption)).

## Depends on / unblocks

- **Depends on:** S1 (fan-out + subscriber registry), S2 (`RedactedEvent` serialization), S3
  (framework, seat auth).
- **Unblocks:** S5 (reconnection resumes this stream).

## Engine surface touched

`EventRedactor.redact(Event, PlayerId)` — already invoked in S1's fan-out. This phase adds the
transport; no new engine calls.

## Tasks

1. **`stream/SseChannel.java`** — `GET /api/events`: resolve the seat token → `PlayerId`, register a
   `Subscriber` (S1) bound to that viewer, and stream each enqueued `(seq, RedactedEvent)` as SSE:
   `id: <seq>\n data: <OutboundJson(redactedEvent)>\n\n`. Use Javalin's SSE support; keep the
   framework glue here, the redaction/queueing in `host/`.
2. **Wire fan-out to live subscribers** — S1's fan-out already redacts per subscriber and enqueues;
   this phase makes a real SSE connection a registered subscriber and drains its queue to the socket.
   Handle backpressure/slow-consumer: a bounded queue that, on overflow, drops the connection and
   forces a reconnect (which S5 turns into catch-up), rather than blocking the writer.
3. **The uniform-redaction guard** ([plan Hurdle 10](../plan.md#3-hurdles-and-which-milestone-clears-each)):
   a test-enforced invariant that **no server path serializes a raw `Event` or raw `GameState`** to a
   client socket — only `RedactedEvent`/`PlayerView`. (Structurally this already holds because
   `GameHost` only ever emits `RedactedEvent`; the test locks it.)

## Tests to write

- **Divergence:** two subscribers on seats A and B; submit a command that places a face-down order.
  Assert A's stream shows its own order (type visible per the owner's view) while B's stream shows the
  same event redacted (only the public back / no hidden type) — reusing the engine's own
  `EventRedactorTest` expectations for what's public.
- **Ordering:** both subscribers receive every committed event exactly once, in `seq` order, with a
  contiguous run for a multi-event batch.
- **No-leak:** assert (by scanning the serialized stream, or by construction) that no raw `Event`
  field that should be redacted appears in a non-owner's feed.
- **Slow consumer:** a subscriber that stops draining is dropped without stalling the writer or other
  subscribers.

## Exit checklist

- [ ] `GET /api/events` streams `id: <seq>` + redacted-event JSON for the authenticated seat.
- [ ] Two seats receive correctly-divergent redacted feeds of the same commits.
- [ ] Every committed event reaches every subscriber once, in `seq` order.
- [ ] The no-raw-`Event`/`GameState` invariant is test-enforced.
- [ ] A slow/dead subscriber is dropped without blocking the writer.

## Notes

- The steady-state client channel is **events**, not repeated `viewFor` polling
  ([architecture §5.4](../../architecture.md#54-reconnection--catch-up--leaning-on-replayability)) —
  `viewFor` (S5) is only for bootstrap/reconnect.
- Redaction is per-viewer and already centralized in the engine; the server must never re-implement
  "what's public" — it only calls `EventRedactor.redact`.
