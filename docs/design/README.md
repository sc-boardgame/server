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
| 6 | [Persistence & durability](06-persistence-and-durability.md) | Journal-as-truth across three backends (memory/file/PostgreSQL), the schema, epoch fencing, the manager/lease lifecycle, snapshots-as-cache, restart recovery. |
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
3. **Redact-before-serialize, to a player, always** (ch. 3, 5) — the only domain values that ever
   reach a JSON encoder **on a path a seat can read** are `RedactedEvent`, `PlayerView`, `Rejection`,
   and the catalog. No code path serializes a raw `Event` or raw `GameState` to a seat. **This is
   narrower than it used to read.** Persistence (ch. 6) deliberately serializes the raw, un-redacted
   `Event` via `OutboundJson.encode` into the `game_event` archive table — the plan's own decision
   (persistence/plan.md §6 decision 7): "events are stored raw; redaction is per-viewer and happens
   on the way out." That is not a leak — no code anywhere in this server ever reads `game_event` back
   (verified by grep: every `SELECT ... FROM game_event` in the codebase is test-only introspection);
   the live/redacted paths are rebuilt exclusively by folding `game_entry` **commands** through
   `Engine.reduce` (ch. 6's commands-are-truth/events-are-derived hierarchy). But a reader relying on
   the old, flatter sentence would wrongly conclude the archive can't hold a raw `Event` at all. The
   precise invariant: **redaction gates everything that reaches a player; the archive is a
   deliberately un-redacted permanent record, written but never read back by this server.**

## Status

The server implements phases **S0–S6** (first version) plus the PostgreSQL persistence work
**P1–P3**; `./gradlew build` is green with **256 tests, 256 passed, 0 skipped, 0 failed** —
including every database-backed test, run for real against **PostgreSQL 17**. (It was 253/253/0
at Iteration 5's M10.2–M11.6 engine catch-up and 190/190/0 at P3's original writing; the latest
growth is three `CommandCodecRoundTripTest` additions pinning engine `e16f7ae`'s
`PlacePlanet.Attachment` wire-key rename, not further persistence work.) Engine **M8 (combat) completed during the server's
construction**, and the server absorbed it exactly as the design intended: the S2 drift alarm
flagged the new battle commands/events, and a 14-line codec registry extension covered them — no
structural change (see [ch. 8](08-engine-coupling-and-drift.md)). Engine **M10.2–M11.6** (research/
special orders, then event-card effects) repeated the pattern at a larger scale during Iteration 5
— see [ch. 8](08-engine-coupling-and-drift.md)'s second drift-alarm section and
[ch. 3](03-serialization-codec.md).

**All 40 database-backed tests now run and pass**, against a real `postgres:17-alpine`
Testcontainers instance: `MigrationTest`, `SchemaConstraintTest`, `PostgresJournalTest`,
`PostgresJournalIdempotencyTest`, `PostgresJournalFencingTest`, `AppendAtomicityTest`,
`EventPersistenceTest`, `EventSeqAlignmentTest`, `GameRegistryLeaseTest`, `CompletionDetectionTest`,
`ResumeAcrossRestartTest`, and `GameHostConcurrencyTest[POSTGRES]`. This required bumping
Testcontainers 1.20.4 → 1.21.4 (its docker-java could not negotiate Docker 29's API version at
all, so every DB-backed test had been silently skipping rather than genuinely passing) and fixing
the availability gate to log the underlying failure at WARN instead of conflating "Docker present
but broken" with "no Docker" (ch. 10). The container stack (`Dockerfile`, `docker-compose.yml`) was
also built and run end to end — image build, Compose bring-up, a real 40-command game driven over
HTTP, and restart-resume via a real `docker compose restart` with a pinned `SCBG_GAME_ID` (epoch
1→2, no duplicate rows) — see ch. 6 and ch. 9. One real bug was found and fixed in that pass:
`docker-compose.yml` never forwarded `SCBG_GAME_ID` into the container, so the documented resume
workflow was dead on arrival.

**What this does *not* mean:** all 40 tests passing on first execution is genuinely good evidence,
but it is not proof that every reasoned-through defect is now impossible. The Critical F1 defect
closed during P2's adversarial review (ch. 6) was a hole in the append-definitiveness contract
that requires a commit to succeed *while* its acknowledgement is lost *and* a lease is revoked in
the window between — a three-way interleaving no ordinary test run reliably reproduces. F1's
regression tests now run and pass, which is real evidence the fix behaves correctly under the
conditions they set up; it is not evidence the interleaving itself has ever been forced to occur.
See ch. 6 for the precise statement. The existing S1–S6 material (memory/file journal, HTTP, SSE,
redaction, engine coupling) remains exercised exactly as before. See each chapter's "Known limits"
for the genuine remaining follow-ups (e.g. the fold-timing measurement, taken at 447 commands but
not at the plan's 3000-command scale — ch. 6).
