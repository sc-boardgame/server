# 5. Observe & reconnect

> Package: `scboardgame.server.stream` (`SseChannel`) + `scboardgame.server.http` (`ViewHandler`).
> Builds on the `Subscriber` + fan-out of [ch. 2](02-concurrency-and-pipeline.md) and the
> `OutboundJson` of [ch. 3](03-serialization-codec.md).

Observing the game = receiving the same redacted event deltas a player's own commands produce, plus
everyone else's, in the one global `seq` order — each event redacted for the observing seat. Two
seats legitimately see different projections of the same `seq`.

## Global sequence numbers

The single writer stamps every emitted `Event` with a monotonic global `seq` as it appends to the
journal (ch. 2). This total order *is* the command-log order, so it is replayable and stable. A batch
from one `reduce` gets a contiguous run of seqs.

## The SSE feed — `GET /api/events`

`SseChannel` registers a `Subscriber` bound to the seat's viewpoint and drains its queue to the
socket. Each delivery is one SSE message:

```
id: <seq>
data: <OutboundJson.eventEnvelope(seq, event) as compact JSON>

```

- The **`id:` is the `seq`** — this is what the browser/`EventSource` sends back as `Last-Event-ID` on
  reconnect.
- The **`data:` is the self-describing event envelope** (`{apiVersion, seq, event}`), so a client can
  process a delivery without cross-referencing the `id:` line.
- No custom `event:` name for normal deliveries (Javalin defaults it to `message`); the envelope
  already tags the payload's own `@kind`.

### Auth timing (a Javalin SSE gotcha)

Javalin's `SseHandler` writes HTTP `200` + the `text/event-stream` headers and flushes them **before**
it ever invokes the `Consumer<SseClient>`. So a `401` can't be produced from inside the SSE consumer.
`SseChannel` therefore adds a `before` filter that resolves the seat token ahead of the handshake (for
the real 401), and re-resolves it inside the consumer (cheap, guaranteed to succeed) to obtain the
viewpoint.

### Backpressure / slow consumers (never a silent gap)

A live SSE feed must never skip a `seq` on a still-open connection — that would be an undetectable
gap. The `Subscriber.deliver` path is non-blocking and sets a sticky `overflowed()` flag when its
bounded queue rejects a delivery. The drain loop blocks on `Subscriber.take()` and checks
`overflowed()` after each item; on overflow it **closes the connection** (and unsubscribes) rather
than forwarding past the gap. The client then reconnects and catches up via `Last-Event-ID` (below).
None of this ever blocks the writer thread.

### Keepalive (an idle stream still writes)

A turn-based feed is idle most of the time — minutes can pass between commands — and an idle TCP
connection carrying no bytes is not one anything in the path agrees is alive. A carrier NAT or proxy
reaps it; a sleeping phone has its sockets torn down by the OS. Neither peer is told.

So the drain loop waits with a timeout (`SseChannel.DEFAULT_KEEPALIVE_MILLIS`, 15s) rather than
indefinitely, and writes an SSE **comment** line for every timeout that passes with nothing to send:

```
: keepalive

```

A comment carries no `id:` and no `data:`, so a spec-compliant client neither mistakes it for a
delivery nor lets it disturb `Last-Event-ID` resumption. What it is, is *bytes* — which is what all
three parties needed:

- **Intermediaries** see a live connection and stop reaping it.
- **The client** has traffic to measure. `ui-console`'s `EventStream` watchdogs its own reads and
  reconnects when they go silent; without periodic traffic that watchdog cannot tell "quiet" from
  "dead" and must reconnect on every quiet window.
- **This server** learns when a connection has died. Javalin's emitter marks the client closed when
  a write fails rather than throwing, so the failed keepalive is what lets the next loop check see
  `terminated()` and release both the handler thread and the `Subscriber` registration. Before the
  keepalive, a client that vanished without a close handshake left the drain loop parked on
  `Subscriber.take()` indefinitely — with the subscriber still in the fan-out — until an event
  happened to be delivered to it.

The period is well under the shortest idle timeout anything in the path is likely to apply (carrier
NATs commonly reap at 30s; the client watchdog is 60s), so several keepalives are missed before any
of them concludes the connection is gone.

## Bootstrap snapshot — `GET /api/view`

`ViewHandler` resolves the seat, atomically reads the `(PlayerView, watermark)` pair from `GameHost`
(the `Committed` bundle, ch. 2), and responds:

```json
{ "apiVersion": 1, "seq": <watermark>, "view": { "...redacted PlayerView..." } }
```

The `PlayerView` is already redacted by the engine (`RedactedOrder`s, `Rng` blanked to a seeded zero,
opponents' hands as opaque counts). The **`seq` is the watermark** — the highest `seq` reflected in
exactly the state the view was computed from — so the client knows precisely where to resume the live
feed. The atomicity (one `current.get()`) is what makes "snapshot then resume" gap-free and
dup-free.

## Reconnect / catch-up — `Last-Event-ID`

On `GET /api/events` with a `Last-Event-ID: <lastSeen>` header, the resume path uses
**subscribe-then-backfill** to avoid both gaps and duplicates at the replay→live boundary:

1. **Subscribe first** (register the live `Subscriber` before anything else), so no event committed
   from now on can be missed.
2. **Read the watermark `W`** strictly *after* subscribing. Any event with `seq > W` is guaranteed to
   still reach the subscriber's queue (its seq wasn't even assigned when we subscribed).
3. **Backfill `(lastSeen, W]`** by re-redacting the journal's raw events for this viewer
   (`EventRedactor.redact`) and sending them `id:<seq>`.
4. **Drain the live feed**, skipping any delivery with `seq ≤ W` (already replayed) to de-dup the
   boundary. From `W+1` on it's the normal live drain.

**Straddling-batch subtlety:** the backfill scans the whole journal and filters per-*event* `seq`,
not per-*entry* `firstSeq` — because one multi-event batch can straddle `lastSeen` (the drain loop
sends one event per SSE message, so a connection can drop mid-batch). Filtering whole entries by
`firstSeq ≥ lastSeen+1` would silently drop a straddling batch's tail. Re-redacting from the journal's
raw events (rather than caching per-viewer redacted history) keeps memory flat and reuses the durable
truth.

## Retention window & re-bootstrap

`SseChannel` has a configurable `retentionWindow` (default 10 000 events). If a reconnecting client is
too far behind (`watermark - lastSeen > retentionWindow`), instead of replaying it sends a distinct
SSE control frame:

```
event: bootstrap-required
data: { "apiVersion": 1, "watermark": <seq> }

```

…then closes. The client's contract: fetch `GET /api/view`, then reconnect with **that response's own
`seq`** as the next `Last-Event-ID` (not the control-frame watermark — that is only a lower bound).
Because the journal is the re-foldable truth (ch. 6), the window is a **tuning knob, not a correctness
boundary**: worst case is always "re-bootstrap from `viewFor`".

## The bootstrap / steady-state split

This mirrors the engine's own view design: **`viewFor` = bootstrap/reconnect, events = steady state.**
The client bootstraps once from `GET /api/view`, then lives on the event feed; it does *not* poll
`viewFor` per command. Don't blur the two.

## Divergence, concretely

Redaction is per-viewer, so seat A and seat B receive different projections of the same `seq`. Note:
a *face-down order's type* is hidden from **every** viewer including its owner (`PLAN-BG-060`), so it
does not diverge. A genuinely owner-only event — e.g. `StartingHandDrawn` (full hand for the owner,
empty for everyone else) — is what actually differs between two seats' feeds. The server never
re-derives "what's public"; it only calls `EventRedactor.redact`.
