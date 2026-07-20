# Single-Game Server — Implementation Plan (first version)

This document is the **index and build order** for the server described in
[`../architecture.md`](../architecture.md). `architecture.md` says *what* the server is; this file
says *what to build first, in what sequence, and why*, and calls out the concrete hurdles each
milestone clears. It mirrors the discipline of the engine's own
[`rulesEngine/docs/implementation-plan.md`](../../../rulesEngine/docs/implementation-plan.md):
walking-skeleton-first, each milestone ends with a clear exit criterion, and the risky
architectural bets are proven before the easy surface area is filled in.

**This file is the overview; each milestone has its own executable phase document** under
[`phases/`](phases/), detailed enough for a cold-start coding agent to pick up: engine signatures it
interoperates with (verified against the engine sources), file-by-file tasks, the exact tests to
write, and an exit checklist. Read this file for the shape and sequencing, then open the phase file
for the milestone you're implementing.

**How an agentic team should use this.** The phases are **mostly sequential** (see
[§6](#6-sequencing-rationale-at-a-glance)): S0→S1→S2 is the critical path and must not be
parallelized away, since each proves a foundation the next leans on. Within a phase, the file-by-file
tasks are the parallelizable unit — a phase can be handed to one agent, or its tasks split across a
small team with the exit checklist as the shared definition of done. Assign **one phase at a time**;
do not start S3 endpoints before S2's codec and its drift alarm exist. When a phase closes, record
what shipped (and any correction discovered) in that phase file, the same way the engine appends an
"As implemented" note to its milestone plans.

Section references of the form (§N) point into [`../architecture.md`](../architecture.md) unless
noted otherwise. Rule IDs (`PLAN-BG-040`, …) refer to
[`rulesEngine/docs/rules.md`](../../../rulesEngine/docs/rules.md).

---

## 1. Guiding principle: prove the wrapper's spine, not the endpoint list

The endpoints are not the risk. The engine already hands us a pure, deterministic core; a naïve
reading says "just expose `reduce`/`viewFor`/`legalCommands` over HTTP and we're done." Three
things make it more than that, and they are exactly the parts to prove first:

1. **The single-writer authority pipeline.** The engine guarantees determinism *only if* commands
   are applied in one total order against one authoritative state (§2.2). Turning concurrent HTTP
   requests into that one serialized order — and getting global event sequence numbers, the
   journal append, and the subscriber fan-out to happen in exactly one place — is the load-bearing
   concurrency decision. If it's wrong, every endpoint on top of it is unsound.
2. **The serialization boundary.** The engine defines **no wire format** for
   `Command`/`Event`/`PlayerView`/`Rejection` (only the catalog has a JSON exporter, §4). Defining
   that mapping, over a sealed hierarchy that already has **26 commands and 54 events** and keeps
   growing, is the single biggest chunk of net-new work — and the one most exposed to engine
   churn.
3. **Per-player redaction on the wire.** Two seats must see legitimately different projections of
   the same event `seq`, and no code path may ever serialize an un-redacted `Event` or raw
   `GameState` to a client (§4.1, §6). This has to be true from the first streamed event, not
   retrofitted.

So the plan proves (1), (2), and (3) on the smallest real gameplay that exercises them — a game
created from `GameState.newGame`, driven through Setup and one no-combat round — before adding
reconnection, durability, or spectating. **Everything is additive behind the `GameHost` seam and
the codec seam once those three are proven.**

Two corollaries, stated up front because they save rework:

- **Relay, never re-derive.** The server never recomputes game logic from state diffs and never
  re-implements legality. It forwards redacted events and passes `Engine.legalCommands` straight
  through. New game facts (combat, Brood War) show up as new events/commands automatically; the
  server's job is to *transport* them, not understand them.
- **Install the drift alarm before the surface grows.** The sealed-subtype contract test (§4.3)
  goes in with the codec at S2, while the surface is 26/54 — not after M8 combat has doubled the
  command set. A missing codec entry must be a build failure, never a runtime surprise.

---

## 2. The engine baseline this targets (as of 2026-07-19)

The plan is written against the engine *as it exists today*, not an imagined finished one. The
relevant facts, verified against the engine sources:

| Fact | Value | Consequence for the server |
|------|-------|----------------------------|
| Milestone status | **M0–M7 done; M8.1 (combat data) partially landed** | The whole no-combat game runs; combat is stubbed (below). |
| From-scratch game creation | `GameState.newGame(PVector<PlayerId>, Ruleset, long seed)` — a public **main-source** factory returning a state on `Frame.SetupFrame` | Real bootstrap without a fixture (§9); this is the primary bootstrap path. |
| Setup | Fully command-driven (M6): `ChooseFaction`, planet/base placement, `PlaceZAxisRoute`, `PlaceStartingForces`, plus auto-cascade steps | The codec and the "drive a game" tests must cover Setup, not just the round loop. |
| Command surface | **26** `Command` permitted subtypes | The inbound codec registry enumerates all 26 (S2). |
| Event surface | **54** `Event` permitted subtypes | Outbound is reflection-driven so all 54 serialize for free (S2). |
| Frames present | `SetupFrame`, `PlanningFrame`, `ExecutionFrame`, `BuildFrame`, `RegroupingFrame`, `MobilizeFrame`, `BattleFrame` (minimal stub), `GameOverFrame` | `GET /api/status` derives round/phase/turn off `flow.stack()`'s root/head. |
| Combat | **Stub.** Real 9-step `BattleFrame` driver is M8, not built; movement into an enemy area auto-resolves via the M7.3 placeholder | The server relays the stub outcome today and absorbs real combat as codec entries later. |
| Wire format | **None** for `Command`/`Event`/`RedactedEvent`/`PlayerView`/`Rejection`; only `CatalogExporter.toJson` exists | The serialization boundary is entirely the server's work (S2). |
| Catalog export | `CatalogExporter.toJson(catalog)`, `CATALOG_SCHEMA_VERSION == 16` | `GET /api/catalog` calls it directly; never re-implemented. |
| Facade | `Engine` = `reduce` / `viewFor` / `legalCommands`; `EngineImpl(Catalog)` | The server depends on this and the public sealed types only. |
| Toolchain | Engine targets **Java 24** | The server matches it; a composite build needs the same JDK. |
| Redaction | Strictly per-`PlayerId` (`viewFor`, `EventRedactor.redact`); **no spectator viewpoint** | Player-only feeds first; spectating is an open question (§6.1). |

> These numbers drift every engine milestone. Before starting S2, re-verify the command/event
> counts with `getPermittedSubclasses()` (the contract test does this mechanically) rather than
> trusting this table.

---

## 3. Hurdles, and which milestone clears each

Called out explicitly because a first version that ignores these will either not compile against
the real engine or will silently ship a redaction/ordering bug.

1. **A large, still-moving codec surface (26 commands / 54 events).** *The biggest net-new work.*
   Outbound is generic (reflection over record components, following `CatalogExporter`), so 54
   events cost roughly one serializer. Inbound is not generic-for-free: 26 command variants must
   each be reconstructable from JSON, strictly. **Mitigation:** reflection-driven outbound + one
   inbound registry + the sealed-subtype contract test as a build-time drift alarm. → **S2.**

2. **Composite (non-scalar) typed ids.** The "unwrap a single-component id record to a bare
   scalar" rule (§4.4) only covers simple ids (`CardId(int)`, `PlanetId`). Several ids the codec
   must round-trip are *composite* — `OrderId(owner, type, special, index)`, the sealed
   `ResourceCardId` (`AreaResourceCardId`/`PermanentResourceId`), `RouteEndpoint(planet, side)`,
   grid coordinates — and cannot flatten to one string. **Mitigation:** define the encoding per id
   *shape* (scalar-unwrap for single-component, structured object for composite), and add a
   per-id-type round-trip test. Do this once, apply it to both the catalog dump and the live feed
   so they agree. → **S2.**

3. **Setup is interactive and command-driven (good news with a tail).** `newGame` gives a real
   bootstrap, but the very first commands a client sends are Setup commands against `SetupFrame`,
   some of which are structurally unusual (bundled `PlaceStartingForces`, the z-axis bounce with
   its stored `pendingZAxisRoutePlacement` cursor). **Mitigation:** the walking-skeleton test
   drives `newGame` → Setup → round, so the codec and pipeline are exercised on Setup from S1/S2,
   not just the round loop. → **S1, S2, S3.**

4. **Combat is a stub in the engine.** A "full game" the server can drive today auto-wins battles
   (M7.3). If the plan promises "real combat" it will mislead. **Mitigation:** the first server
   version explicitly supports the game *as the engine plays it today*; real combat (engine M8)
   arrives as new codec entries the contract test will flag, with no server structural change. →
   stated in every relevant exit criterion; **no dedicated milestone** (it's engine work).

5. **No spectator viewpoint in the engine.** Redaction requires a real `PlayerId`; a caster/replay
   viewer has no clean viewpoint (§6.1). **Mitigation:** make the viewpoint an explicit parameter
   (seat token) from S3, reserve a `spectator` pseudo-viewpoint in the wire contract, and *do not*
   bake in the fragile interim public-only projection. Pursue the engine change separately. →
   **S3/S4 design; resolution deferred.**

6. **Test-scope fixtures aren't on the server classpath.** `GameStateBuilder`/`GameStateFixtures`
   live in the engine's **test** sources, so a server test wanting a specific mid-game state can't
   import them. **Mitigation:** default to driving there via commands from `newGame`; if that gets
   painful, request an engine `test-fixtures` artifact or carry a tiny server-side builder over
   public state types. → **decided at S1**, revisited if needed.

7. **Engine churn breaking the build.** A composite build picks up engine changes live, so a
   breaking engine change breaks the server build. **Mitigation:** the facade-only import ban
   (ArchUnit/import-scan test) plus the contract test localize almost every break to one file (the
   codec) with a clear message. → **S0 (ban), S2 (contract).**

8. **Java 24 toolchain + composite build.** The server must build on the same JDK the engine
   compiled with; JavaExec/toolchain mismatches bite (the engine already hit this). **Mitigation:**
   pin `JavaLanguageVersion.of(24)` and use `includeBuild("../rulesEngine")` for the dev loop, with
   a published-jar fallback once the engine stabilizes. → **S0.**

9. **Java-serialization snapshots are brittle across engine changes.** `GameState` is
   `Serializable`, but a serialized snapshot freezes a `serialVersionUID` and Setup's RNG outcomes;
   an engine change can make it unloadable. **Mitigation:** make the **journal the durable truth**
   and, crucially, seed it from `{players, ruleset, seed}` (re-foldable through `newGame` +
   `reduce`), treating any `GameState` snapshot as a pure cache/optimization (§7). → **S6.**

10. **Redaction must cover the event feed *and* every snapshot, uniformly.** It is easy to redact
    `viewFor` and forget that streamed events need the same treatment (or vice-versa). **Mitigation:**
    a single rule — *serialize only `RedactedEvent` and `PlayerView`, never a raw `Event`/`GameState`*
    — enforced by a test that asserts no handler path emits an un-redacted domain value, plus reuse
    of the engine's own `EventRedactorTest` expectations. → **S4.**

---

## 4. Cross-cutting conventions (upheld on every milestone)

Not milestones — standing rules for *how* each milestone is built. They mirror the engine's own §2
conventions.

- **Facade-only dependency on the engine.** Imports limited to `engine.Engine`, `EngineImpl`, and
  the public sealed value types (`Command`, `Event`, `Rejection`, `ReduceResult`, `PlayerView`,
  `RedactedEvent`, `EventRedactor`, `Catalog`, `CatalogExporter`, and the public `engine.state`/
  `engine.catalog` types they traffic in). **Never** `engine.reduce.*`, `Decider`, `Applier`, or
  any internal. Enforced by an ArchUnit (or import-scanning) test in the server's own suite (S0).
- **Redact before serialize, always.** The only domain values that reach a JSON encoder are
  `RedactedEvent`, `PlayerView`, `Rejection`, and the catalog. There is no code path that
  serializes a raw `Event` or raw `GameState` to a normal seat (an admin raw-state dump, if ever
  built, is a separate access-controlled concern, §8).
- **The contract test is the drift alarm.** Reflect over `Command` / `Event` / `RedactedEvent`
  permitted subtypes and fail the build if the codec doesn't handle every one. Runs from S2 on.
- **Versioned wire envelope.** Every payload carries a version tag: reuse `CATALOG_SCHEMA_VERSION`
  for the catalog; define a small `apiVersion` for the command/event envelope. Sealed variants
  serialize as `{"kind"/"type": "<SimpleName>", ...}`; ids follow the §4.4 encoding rule.
- **Relay, never re-derive.** No server code evaluates a rule, computes legality, or infers game
  state from event diffs. `legalCommands` is passed through; events are forwarded.
- **Layered tests, from the first milestone that can support each:** codec round-trips; the
  sealed-subtype contract test; pipeline tests (submit → assert returned events + `status` + each
  subscriber's correctly-redacted batch); concurrency tests (total `seq` order, no lost/dup
  events, reads never torn); reconnection tests (`Last-Event-ID` catch-up + `viewFor` fallback);
  journal-replay tests (fold a recorded journal to `current`).
- **Match the engine's ethos of leanness.** Prefer a small embedded server + a single JSON library
  over a heavyweight framework; the per-game-process model wants fast startup (§3.1).

---

## 5. Milestones — the phase map

Each milestone has its own **executable phase document** in [`phases/`](phases/): goal,
dependencies, the engine surface it touches (verified signatures), file-by-file tasks, the exact
tests to write, and an exit checklist. This table is the map; open the linked file to implement.

Key files follow the [architecture §3](../architecture.md#3-module--build-layout) layout
(`host/ http/ codec/ stream/ auth/ bootstrap/`).

| Phase | Title | Critical path | Depends on | One-line goal |
|-------|-------|:---:|-----------|---------------|
| [S0](phases/s0-scaffolding.md) | Scaffolding, engine linkage, facade ban | ● | — | Compiling project that resolves the engine and enforces facade-only coupling via a build-failing test. |
| [S1](phases/s1-gamehost-pipeline.md) | `GameHost` + single-writer pipeline | ● | S0 | Prove the authority pipeline (one total order, global `seq`, journal, per-seat redaction) driven from a test — no HTTP. |
| [S2](phases/s2-codec.md) | Serialization boundary + drift alarm | ● | S1 | Reflection-driven outbound (`RedactedEvent`/`PlayerView`/`Rejection`) + strict inbound command registry + the sealed-subtype contract test. |
| [S3](phases/s3-http-control-reads.md) | HTTP control + reads | | S1, S2 | `POST /commands` + `legal-commands`/`status`/`catalog`/`meta`/`health` over Javalin; minimal seat auth. Game drivable over the wire. |
| [S4](phases/s4-observe-sse.md) | Observe channel: SSE + redaction + `seq` | | S1–S3 | `GET /events` SSE; per-subscriber redaction; two seats see correctly-divergent feeds. |
| [S5](phases/s5-view-reconnect.md) | Bootstrap/reconnect | | S1–S4 | `GET /view` snapshot + `Last-Event-ID` resume, with `viewFor` re-bootstrap past the window. |
| [S6](phases/s6-durability-provisioning.md) | Durability + provisioning | | S1–S5 | Durable journal seeded from `{players, ruleset, seed}` (re-foldable), `POST /admin/bootstrap`/`snapshot`, replay proof. |

**S0–S2 are the critical path** (the spine and the codec) and must be built in order — each proves a
foundation the next leans on. S3–S5 are the endpoint surface and the observe/reconnect split; S6 is
the durability/provisioning cap. Combat (engine M8) and later engine milestones are **not** server
phases: they arrive as new `Command`/`Event` variants that S2's contract test flags and the codec
absorbs, with no structural change (see [§6](#6-sequencing-rationale-at-a-glance)).

---

## 6. Sequencing rationale at a glance

- **S0–S2 are the critical path.** The pipeline (S1) and the codec (S2) are the two subsystems
  that, if wrong, invalidate everything above them — the same reason the engine front-loaded its
  flow machine and view projector. Do not start endpoints (S3) before the codec and its drift alarm
  exist, or the endpoint work will be built on an un-tested boundary.
- **The contract test lands with the codec (S2), not later,** while the surface is 26/54 — before
  engine M8 combat grows it. Installing the drift alarm early is the whole point of §4.3.
- **Observe (S4) precedes reconnect (S5)** because resumption is defined in terms of the `seq`
  stream S4 establishes; there's nothing to resume until the live feed exists.
- **Durability (S6) is intentionally last** because the journal is re-foldable and the catch-up
  window is a tuning choice, not a correctness one (§7): worst case is always "re-bootstrap from
  `viewFor`," which S5 already provides. The first cut can run entirely in-memory.
- **Combat, Brood War, and later engine milestones are *not* server milestones.** They arrive as
  new `Event`/`Command` variants; the contract test flags them, the codec grows by a few entries,
  and the reflection-driven outbound serializes the new events for free. The server's structure
  doesn't move.

---

## 7. Open decisions to make before S0

These are the §12 open questions, carried here with a recommendation so S0 can start without
blocking. Confirm the ones marked ★ with the user, as they shape the build.

1. **Framework (§3.1).** ★ Javalin (recommended) vs. plain `jdk.httpserver` vs. Spring. Reversible;
   scoped to `http/`+`stream/`.
2. **JSON library + discriminator convention (§4).** Jackson polymorphic types (recommended) vs.
   extending the engine's hand-rolled JSON. Pick the `"kind"`/`"type"` discriminator and the id
   encoding once, and apply to both catalog and live feed.
3. **Durability depth for the first cut (§7).** In-memory journal + shutdown snapshot (recommended
   for S1–S5) → durable file journal at S6.
4. **WebSocket (§5.3).** SSE + `POST /commands` first (recommended); duplex WS later if a client
   wants one socket.
5. **Spectator viewpoint (§6.1).** ★ Ship player-only first (recommended), reserve a `spectator`
   pseudo-viewpoint in the wire contract, and pursue the engine's public-redaction addition
   separately rather than baking in the fragile interim projection.
6. **Test-state access (§9 / Hurdle 6).** Drive to mid-game states via commands from `newGame`
   (recommended default); escalate to an engine `test-fixtures` artifact only if that proves
   painful.
7. **Toolchain/linkage (§3 / Hurdle 8).** Java 24 + `includeBuild("../rulesEngine")` for the dev
   loop (recommended), published-jar pin once the engine stabilizes.

---

## 8. Implementation status

**All of S0–S6 are implemented and green** (`./gradlew build`, 78 tests). Each phase doc under
[`phases/`](phases/) carries an **"As implemented"** note recording what shipped and every
correction found against the real engine. Summary of what landed:

| Phase | Status | Shipped |
|-------|:---:|---------|
| [S0](phases/s0-scaffolding.md) | ✅ | Java 24 composite build (engine located by upward search + `dependencySubstitution`), package skeleton, ArchUnit facade ban. |
| [S1](phases/s1-gamehost-pipeline.md) | ✅ | `GameHost` single-writer pipeline: one total order, global `seq`, journal, lock-free reads, per-seat fan-out redaction. |
| [S2](phases/s2-codec.md) | ✅ | Reflection-driven outbound (70 events / 80 rejections / `PlayerView`), strict 40-command inbound registry, sealed-subtype drift alarm. `@type`/`@kind` discriminators. (Counts as of engine M8 complete; were 54/52/26 at S2.) |
| [S3](phases/s3-http-control-reads.md) | ✅ | Javalin `POST /api/commands` + `legal-commands`/`status`/`catalog`/`meta`/`health`, bearer seat auth (401/400/403/422). |
| [S4](phases/s4-observe-sse.md) | ✅ | `GET /api/events` SSE, per-subscriber redaction, two seats divergent, slow-consumer drop (no silent gap). |
| [S5](phases/s5-view-reconnect.md) | ✅ | `GET /api/view` + atomic `(view, watermark)`, `Last-Event-ID` subscribe-then-backfill resume, retention window + re-bootstrap signal. |
| [S6](phases/s6-durability-provisioning.md) | ✅ | Durable JSONL journal seeded from `{players,ruleset,seed}` (events re-folded), snapshot-as-cache, `POST /admin/bootstrap`/`snapshot`, restart recovery. |

**Engine M8 combat — landed and absorbed.** During construction the engine completed M8 (real
combat); the S2 drift alarm flagged the 14 new battle commands and the codec registry absorbed them
with no structural change (no new id shapes; one new enum, serialized generically). This is the
architecture working as designed — later engine milestones (Brood War, variants) arrive the same way.

**Open follow-ups (small, isolated):** the spectator viewpoint still needs the engine
public-redaction addition (§6.1); `ViewHandler`/`SseChannel` are not yet `GameHostRegistry`-aware, so
they observe the startup game after an `/admin/bootstrap` hot-replace (see the S6 note). (A Gradle
`application`/`run` task was added alongside the quickstart docs.)

The engine surface counts and signatures in §2 were **verified against the sources during
implementation** — several table entries were corrected in the phase docs' "As implemented" notes
(notably: `Rng` lives in `engine.state` not `engine.rng`; the engine is compiled *without*
`-parameters`; `UnitId`/`BaseId`/`TransportId`/`ModuleDefId` are composite ids; the flow-stack index
0 is the active frame, not the phase frame).
