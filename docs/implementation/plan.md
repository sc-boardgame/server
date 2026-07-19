# Single-Game Server — Implementation Plan (first version)

This document is the **build order** for the server described in
[`../architecture.md`](../architecture.md). `architecture.md` says *what* the server is; this file
says *what to build first, in what sequence, and why*, and calls out the concrete hurdles each
milestone clears. It mirrors the discipline of the engine's own
[`rulesEngine/docs/implementation-plan.md`](../../../rulesEngine/docs/implementation-plan.md):
walking-skeleton-first, each milestone ends with a clear exit criterion, and the risky
architectural bets are proven before the easy surface area is filled in.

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

## 5. Milestones

Each milestone lists its **goal**, **scope/tasks**, **key files** (per the §3 layout:
`host/ http/ codec/ stream/ auth/ bootstrap/`), and the **exit criterion** that says it's done.
S0–S2 are the critical path (the spine and the codec); S3–S5 are the endpoint surface and the
observe/reconnect split; S6 is durability + provisioning hardening.

### S0 — Scaffolding, engine linkage, and the facade ban
**Goal:** a compiling server project that resolves the engine as a dependency and enforces the
one load-bearing dependency rule from day one.

- Gradle (Kotlin DSL), **Java 24** toolchain (`JavaLanguageVersion.of(24)`, matching the engine),
  JUnit 5.
- Engine linkage via a **composite build** (`includeBuild("../rulesEngine")`) so engine changes are
  picked up without publishing; leave a published-jar path as a documented fallback (Hurdle 8).
- The §3 package skeleton: `host/ http/ codec/ stream/ auth/ bootstrap/ ServerMain.java`.
- The **facade-ban test** (ArchUnit or a simple import scanner): fail if any server class imports
  `engine.reduce..`, `engine.reduce.decider..`, `engine.reduce.applier..`, or any non-public
  engine internal (Hurdle 7).

**Exit:** `./gradlew build` compiles an empty server against the composite-built engine, one
trivial test is green, and the facade-ban test runs (and fails loudly when fed a deliberate
illegal import).

### S1 — `GameHost` + the single-writer pipeline (no HTTP)
**Goal:** prove the authority pipeline end to end, driven from a test, before any transport exists.
This is the server's equivalent of the engine's M2 — the single most important architectural
validation.

- `GameHost`: the one stateful object (§2.1), holding the immutable `Catalog`, an `EngineImpl`,
  `AtomicReference<GameState> current`, the append-only in-memory journal
  (`(seq, Command, events, rngAfter)`), and the subscriber registry (empty for now).
- The **single-writer submit path** (§2.2/§2.3): one serialized executor; `submit(command)` reads
  `current`, calls `reduce`, on `Refused` returns the `Rejection`, on `Reduced` assigns a
  contiguous run of global `seq`s, appends to the journal, atomically publishes `next`, and returns
  the caller's own redacted events. Reads (`viewFor`, `legalCommands`, status) go lock-free off the
  `current` reference.
- **Bootstrap** from `GameState.newGame(players, ruleset, seed)` (Hurdle 3/6): the walking-skeleton
  test creates a real game and drives it through **Setup and one no-combat round** by feeding
  `legalCommands` output back into `submit` (the accept/offer loop the engine's own property tests
  use). Decide here how server tests reach a specific mid-game state (default: drive via commands).
- **Key files:** `host/GameHost.java`, `host/Journal.java`, `bootstrap/Bootstrap.java`.

**Exit:** a test drives `newGame` → Setup → a full no-combat round purely through `submit`; every
accepted command was offered by `legalCommands` and vice-versa; state advances functionally and
the flow stack lands back in a fresh `PlanningFrame`; a concurrency test hammering `submit` from
many threads yields a single total `seq` order with no lost/duplicated events and no torn read.

### S2 — The serialization boundary (codec) + the drift alarm
**Goal:** the JSON ⇄ engine-type mapping, and the contract test that keeps it honest as the engine
grows. This is the biggest net-new subsystem (Hurdle 1/2).

- **Outbound (engine → JSON):** a reflection-driven serializer over record components / sealed
  subtypes / enums / collections, following `CatalogExporter`'s conventions exactly (§4.1) — `kind`
  discriminator on sealed variants, scalar-unwrap for single-component ids. Covers `RedactedEvent`,
  `PlayerView`, `Rejection` (with its `RuleId`). All 54 event variants serialize by construction.
- **Catalog:** `GET /api/catalog` returns `CatalogExporter.toJson(catalog)` verbatim — never
  re-implemented.
- **Inbound (JSON → `Command`):** the command-codec registry (§4.2), the one place enumerating all
  26 variants. Strict: malformed/unknown shape → a decode error (surfaced as HTTP 400 in S3), never
  a partial/guessed `Command`. Reconstruct typed ids per their **shape** (Hurdle 2): scalar-unwrap
  for simple ids, structured objects for composite ids (`OrderId`, `ResourceCardId`,
  `RouteEndpoint`, …).
- **The contract test (the drift alarm):** reflect over `Command.getPermittedSubclasses()` and the
  `Event`/`RedactedEvent` permitted subtypes; assert the codec handles every one. A new engine
  variant the codec misses fails the build with a clear message (§4.3).
- **Key files:** `codec/OutboundJson.java`, `codec/CommandCodec.java`, `codec/IdCodec.java`,
  `codec/CodecContractTest` (test).

**Exit:** every one of the 26 `Command` variants round-trips (`Command` → JSON → `Command` equals
original); every `RedactedEvent`/`PlayerView`/`Rejection` serializes to stable, schema-valid JSON;
each composite id round-trips through its own test; the contract test passes against the current
surface and fails when a permitted subtype is removed from the codec.

### S3 — HTTP control + reads (the game becomes drivable over the wire)
**Goal:** a client can drive a whole game over HTTP: create → play Setup → play a no-combat round.

- Framework: **Javalin** (embedded, first-class SSE/WS, fast startup — §3.1), wired to one
  `GameHost`. The framework touches only `http/` and `stream/`.
- **Control:** `POST /api/commands` — authenticate the seat token → `PlayerId`, assert
  `command.player() == that PlayerId` (403 on mismatch, Hurdle 5), decode (400 on malformed),
  `submit`, respond `200` + the caller's redacted events (with `seq`s), or `409`/`422` + the
  `Rejection` JSON (carrying its `RuleId`) when the engine refuses.
- **Reads:** `GET /api/legal-commands` (straight `Engine.legalCommands` passthrough — note the M4.5
  caveat: one canonical payment per candidate, not the unbounded payment space), `GET /api/status`
  (round/phase/turn derived from `flow.stack()`), `GET /api/catalog` (S2), `GET /api/health`,
  `GET /api/meta` (game id, seats, ruleset, `apiVersion`).
- **Minimal seat auth** (`auth/`): the bootstrap step mints one opaque seat token per `PlayerId`; a
  token resolves to a `PlayerId` and *only* selects the viewpoint / authorizes acting as that
  player (§6). Keep the check pluggable (Hurdle 5) so a manager can later supply signed tokens.
- **Key files:** `http/CommandHandler.java`, `http/ReadHandlers.java`, `auth/Seats.java`,
  `ServerMain.java`.

**Exit:** a two-seat client, over HTTP only, creates a game and drives it from `newGame` through
Setup and a full no-combat round; illegal commands return the governing `Rejection`+`RuleId`; a
command whose `player()` isn't the seat's player is `403`; malformed JSON is `400`.

### S4 — The observe channel: SSE + per-subscriber redaction + `seq`
**Goal:** connected clients receive the same redacted event deltas in the one global `seq` order,
each redacted for its own seat (§5).

- `GET /api/events`: an SSE stream (`id: <seq>\n data: <redacted event JSON>`), one subscriber per
  seat, registered with `GameHost`.
- **Fan-out on commit:** the single writer, after publishing `next`, redacts each emitted event for
  every subscriber's `PlayerId` (`EventRedactor.redact`) and enqueues `(seq, redactedEvent)` to that
  subscriber's sink. Two seats legitimately diverge (Hurdle 10).
- **The uniform-redaction guard** (Hurdle 10): a test asserting no server path serializes a raw
  `Event`/`GameState`, reusing the engine's `EventRedactorTest` expectations (an opponent never
  sees a hidden order's type in the feed).
- **Key files:** `stream/SseChannel.java`, `stream/Subscriber.java`, plus the fan-out step in
  `host/GameHost.java`.

**Exit:** two SSE clients on different seats receive every committed event in `seq` order, each
correctly redacted for its own viewpoint; the divergence is asserted (seat A sees its own order
type, seat B sees only the public back).

### S5 — Bootstrap/reconnect: `GET /api/view` + `Last-Event-ID` resume
**Goal:** a client with no history bootstraps, and a dropped client resumes exactly (§5.4).

- `GET /api/view`: the `PlayerView` snapshot for the seat, including the `seq` watermark to resume
  the stream from.
- **Resumption:** a reconnecting SSE client sends `Last-Event-ID`; the server replays
  `(seq > lastSeen)` redacted events from a retained window (the journal + a bounded redacted-history
  ring, or re-redacting from the journal's raw events). Past the window → tell the client to
  re-bootstrap via `viewFor` and resume from its watermark.
- **Key files:** `http/ViewHandler.java`, resumption logic in `stream/SseChannel.java`.

**Exit:** a subscriber dropped mid-game and resumed via `Last-Event-ID` receives exactly the events
it missed, in order, with none duplicated; a client resumed past the retention window is told to
re-bootstrap and, after `GET /api/view`, resumes the live feed with no gap.

### S6 — Durability + provisioning hardening
**Goal:** graduate bootstrap and persistence from "good enough to demo" to the §7 hybrid, and give
the future manager a clean provisioning seam.

- `POST /admin/bootstrap`: provision from `{players, ruleset, seed}` → `GameState.newGame` (the
  common case), or from an uploaded serialized state / journal to resume. Admin-only.
- **Durable journal (Hurdle 9):** seed the journal from `{players, ruleset, seed}` (not a serialized
  fixture) so the whole game — Setup shuffles included — re-folds from `newGame(...)` + the command
  log; append each committed `(seq, Command)` to a file. `GameState` snapshots become a pure
  fold-shortcut cache, never the source of truth.
- `POST /admin/snapshot`: force a durable snapshot (ops convenience). `GET` raw-state dump, if
  built, is a *separate* admin-only, access-controlled endpoint — never `/api/view`.
- **Journal-replay test:** fold a recorded journal from `newGame` through `reduce` and assert it
  reproduces `current` — the server-level analogue of the engine's golden replay tests, and the
  proof durability actually works.
- **Key files:** `bootstrap/AdminHandlers.java`, `host/DurableJournal.java`.

**Exit:** the server provisions a fresh game via `newGame`, plays Setup + a round, and on restart
rebuilds the identical `current` by folding the persisted journal; a forced snapshot round-trips;
the replay test is green.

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

## 8. Immediate next step

Start **S0**: stand up the Java 24 Gradle project with the composite build against
`../rulesEngine`, lay down the §3 package skeleton, and write the facade-ban test. The first green
build is an empty `Engine`-backed server plus a facade-ban test that provably fails on an illegal
import — the smallest possible proof that the one load-bearing dependency rule is enforced before
any real code leans on it.
