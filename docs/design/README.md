# Server Design Reference

This folder is the **as-built design reference** for the single-game server: what the running
system actually is, decomposed by concern into focused chapters. It complements the two
higher-level documents:

- [`../architecture.md`](../architecture.md) — the original architecture draft (the *why* and the
  first-principles rationale).
- [`../implementation/plan.md`](../implementation/plan.md) — the staged build order (S0–S6) and each
  phase's "As implemented" note (the *what shipped, in what sequence*).

Where those describe intent and sequence, **this folder describes the finished shape**: the
components, their contracts, the wire formats, and the invariants that hold across the whole server
as it exists today. Every chapter is grounded in the real code (class and endpoint names are exact).

## Reading order

| # | Chapter | What it covers |
|---|---------|----------------|
| 1 | [Overview & scope](01-overview.md) | What the server is, the engine boundary, the one-game-per-process topology. |
| 2 | [Concurrency & the command pipeline](02-concurrency-and-pipeline.md) | `GameHost`, the single-writer pipeline, global `seq`, lock-free reads. |
| 3 | [Serialization & the codec](03-serialization-codec.md) | Reflection-driven outbound, strict inbound, the wire schema, the drift alarm. |
| 4 | [HTTP API](04-http-api.md) | The endpoint surface, request/response shapes, status codes. |
| 5 | [Observe & reconnect](05-observe-and-reconnect.md) | SSE, per-seat redaction, `seq` ordering, `Last-Event-ID` resume, retention. |
| 6 | [Persistence & durability](06-persistence-and-durability.md) | Journal-as-truth, the durable file format, snapshots-as-cache, restart recovery. |
| 7 | [Identity & authorization](07-identity-and-authorization.md) | Seats, bearer tokens, the admin token, the trust model. |
| 8 | [Engine coupling & drift](08-engine-coupling-and-drift.md) | The facade ban, the contract test, staying decoupled, verified engine facts. |
| 9 | [Build, modules & layout](09-build-modules-and-layout.md) | Package layout, the composite build, the Java 24 toolchain. |
| 10 | [Testing](10-testing.md) | The layered test strategy as implemented. |

## The three load-bearing decisions (read these first if nothing else)

1. **Single-writer authority pipeline** (ch. 2) — all commands are applied in one total order by one
   thread against one immutable `GameState`; reads are lock-free. Correctness of everything above it
   depends on this being right.
2. **The codec seam + drift alarm** (ch. 3) — one reflection-driven outbound path and one hand-kept
   inbound command registry, guarded by a test that fails the build when the engine grows a
   command/event the codec doesn't cover.
3. **Redact-before-serialize, always** (ch. 3, 5) — the only domain values that ever reach a JSON
   encoder are `RedactedEvent`, `PlayerView`, `Rejection`, and the catalog. No code path serializes a
   raw `Event` or raw `GameState` to a seat.

## Status

The server implements phases **S0–S6** (first version); `./gradlew build` is green with 78 tests.
Engine **M8 (combat) completed during the server's construction**, and the server absorbed it exactly
as the design intended: the S2 drift alarm flagged the new battle commands/events, and a 14-line codec
registry extension covered them — no structural change (see
[ch. 8](08-engine-coupling-and-drift.md)). See each chapter's "Known limits" for the small, documented
follow-ups.
