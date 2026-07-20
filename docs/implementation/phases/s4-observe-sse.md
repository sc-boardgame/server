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

- **Divergence:** two subscribers on seats A and B; submit commands until an event with genuinely
  owner-only content is emitted, and assert A sees its private content while B sees the same `seq`
  redacted. **Do NOT use a face-down order for this** — `EventRedactor` hides a face-down order's
  *type* uniformly for *every* viewer, including its own owner (`PLAN-BG-060`), so it does not
  diverge. Use an event the engine's own `EventRedactorTest` confirms is owner-only, e.g.
  `StartingHandDrawn` (M6.8: full hand for the owner, empty for everyone else). Reuse the engine's
  redaction expectations; never re-derive "what's public".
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

---

## As implemented (S4 — done)

Shipped in commit "S4: observe channel — SSE + per-subscriber redaction + seq". `./gradlew build`
green; 55 tests (5 new `SseChannelTest`), stable across reruns.

- **`stream/SseChannel`** (`GET /api/events`): registers a `Subscriber` bound to the seat's viewpoint
  with `GameHost.subscribe`, then drains its queue to the socket. SSE message shape:
  `id: <seq>\ndata: <OutboundJson.eventEnvelope(seq,event) as compact JSON>\n\n` (no custom `event:`
  line; the `id:` is what S5's `Last-Event-ID` resumes from).
- **SSE auth timing (verified):** Javalin's `SseHandler.handle` writes status `200` + the
  `text/event-stream` headers and flushes them *before* invoking the `Consumer<SseClient>`, so a
  `401` can't come from inside the consumer. `register` adds `routes.before(PATH, …requireSeat…)`
  ahead of `routes.sse(PATH, …)` for the real 401, and re-resolves the seat in-consumer for the
  viewpoint.
- **Backpressure:** `Subscriber` gained a sticky `overflowed()` (set when the bounded queue rejects a
  `deliver`) and a blocking `take()`. The drain loop checks `overflowed()` after each `take()` and,
  on a drop, closes the connection instead of forwarding past the gap (client reconnects → S5
  catch-up). `deliver` stays non-blocking; the writer thread is never stalled. A test-only
  constructor overload `(host, seats, capacity, path)` lets a test mount a second, tiny-capacity
  endpoint to make overflow deterministic without relying on socket timing.
- **Javalin 7.2.2 SSE API (verified via `javap`):** `JavalinDefaultRoutingApi.sse(String, Consumer<SseClient>)`;
  `SseClient` has `ctx()`, `terminated()`, `keepAlive()`, `onClose(Runnable)`, `close()`,
  `sendData(Object data[, String id])`, `sendEvent(...)`, `sendComment(...)`. A `String` `data` is
  written raw (no re-encoding), so the envelope is pre-serialized to a `String` via `OutboundJson`
  before `sendData`.
- **`BearerAuth`** was widened to `public` so `stream/` can reuse it. `ServerMain` wires the channel
  in; `host/` and `codec/` stay framework-agnostic.
