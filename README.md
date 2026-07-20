# SC Board Game — Single-Game Server (design draft)

A thin, stateful HTTP/streaming server that wraps **one** instance of the
[`rulesEngine`](../rulesEngine) and exposes modern web endpoints to **control** (submit
commands) and **observe** (stream redacted events, fetch snapshots) that single game.

> **Status: first version implemented (phases S0–S6 complete).** The full server is built and
> tested against the engine — a client can drive a whole game (create → Setup → a full no-combat
> round) over HTTP, observe a per-seat-redacted SSE event feed, reconnect via `Last-Event-ID`, and
> the game is durably journalled and restart-recoverable. `./gradlew build` is green (78 tests).
> The architecture plan ([`docs/architecture.md`](docs/architecture.md)) and the staged build order
> ([`docs/implementation/plan.md`](docs/implementation/plan.md)) describe the design; each phase doc
> under [`docs/implementation/phases/`](docs/implementation/phases/) carries an **"As implemented"**
> note recording what actually shipped (and every correction found against the real engine). New here:
> a [quickstart](docs/quickstart.md), a structured [design reference](docs/design/README.md), and an
> AI-agent onboarding guide ([`summarization.md`](summarization.md)). The rules engine it wraps is in
> active development — **M0–M8 are done (combat completed during the server's construction)** of
> M0–M13. When M8 combat landed, the server absorbed it exactly as designed: the S2 drift alarm
> flagged the new battle commands/events and a 14-line codec registry extension covered them, no
> structural change. Later engine milestones arrive the same way.
>
> **Build/run:** requires a Java 24 JDK. `./gradlew build` compiles + tests. The entry point is
> `scboardgame.server.ServerMain` (`main` starts Javalin and prints each seat's bearer token on
> startup; a Gradle `application`/`run` task is a trivial follow-up). Engine linkage is a Gradle
> composite build that locates `../rulesEngine` by walking up ancestor directories (works from a
> sibling checkout or a nested worktree).

## Scope

**In scope — one game, one process.**

- Own the authoritative `GameState` for a single game and thread it through `Engine.reduce`.
- Accept player commands over HTTP, validate them against `legalCommands`, apply them, and
  return the resulting events (or a typed rejection).
- Stream per-player **redacted** event deltas to connected clients (the observe channel).
- Serve bootstrap/reconnect snapshots (`viewFor`) and the static catalog.

**Explicitly out of scope — deferred to a future "manager" layer.**

- Spinning up / tearing down multiple games. This server *is* one game.
- Matchmaking, lobby, game creation UX, account systems.
- Routing/connection-fan-out across many games, load balancing, discovery.

The intended topology is the **dedicated-game-server pattern**: a future manager process
spawns one of these per match and routes players to it — the same model used by real-time
multiplayer backends (a process, or container, per match). This document designs the unit the
manager will orchestrate, and nothing more.

## Is this a good plan?

**Yes — this is the right decomposition, for three concrete reasons:**

1. **It matches the engine's own boundary.** The engine is deliberately a pure, stateless
   function library (`reduce`/`viewFor`/`legalCommands`) with *no* networking, persistence, or
   session concept — see `rulesEngine/docs/architecture.md` §1. A single-game server is exactly
   the "authoritative core of a multiplayer server" the engine says it was built to be wrapped
   by. We're building the wrapper the engine was designed for, at the granularity it assumes.

2. **One-game-per-process keeps the hard part trivial.** The engine's authority model requires
   that commands be applied in a single, well-defined order against one authoritative state.
   Confining a server to one game means that ordering is a single in-process serialized pipeline
   — no distributed consensus, no cross-game contention, no shared mutable state. Scaling is then
   a *manager* concern (spawn more processes), not a rewrite of this server.

3. **It defers the messy, still-undesigned pieces.** Multi-session lifecycle, auth, and
   matchmaking depend on product decisions that don't exist yet. Pushing them up into a later
   manager keeps this layer small, testable, and stable while the engine underneath it is still
   changing week to week.

**The main risks to go in with eyes open (detailed in the plan):**

- The engine defines **no wire format** for commands/events/views (only the catalog has a JSON
  exporter). That serialization boundary is net-new work this server owns, and it must track a
  moving `Command`/`Event` sealed hierarchy. The plan mitigates this with reflection-driven
  outbound serialization (the engine's own `CatalogExporter` precedent) so new event variants
  serialize with zero server changes.
- There is **no spectator viewpoint** in the engine's redaction — `viewFor`/`EventRedactor` are
  strictly per-`PlayerId`. Pure observers need either a small engine addition or an interim
  public-only projection. Flagged as an open question, not silently assumed.
- **Combat is still a stub in the engine.** M7 (Mobilize/movement) is done, but the real 9-step
  battle driver is M8 and only its catalog data has landed so far (M8.1). Movement into an enemy
  area today resolves through the engine's placeholder auto-win (M7.3), which M8 will replace. So
  the first server version drives the game *as the engine currently plays it* — a full no-combat
  round, plus battles that auto-resolve — and absorbs real combat later as new command/event
  codec entries, nothing structural (see [`docs/implementation/plan.md`](docs/implementation/plan.md)).
- The command/event surface is **already large and still growing**: as of engine M8.1 there are
  **26 `Command` variants and 54 `Event` variants**, added at nearly every milestone. The plan
  installs the sealed-subtype contract test (the engine-drift alarm) early, before it grows further.

## Documents

- [`docs/architecture.md`](docs/architecture.md) — the full server architecture plan:
  process/concurrency model, the serialization boundary, the endpoint surface, event streaming
  and resumption, persistence, security, and how it stays decoupled from the moving engine.
  Includes a [detailed architecture diagram](docs/architecture-diagram.png).
- [`docs/implementation/plan.md`](docs/implementation/plan.md) — the staged build order for a
  first version of the server: milestones S0–S6, the hurdles each one clears, and the exit
  criterion that says it's done. `architecture.md` says *what* the server is; this says *what to
  build first, in what order, and why*, mirroring the engine's own implementation-plan discipline.

## Relationship to the engine

This server depends on the engine **only through its public facade and sealed public types**
(`engine.Engine`, `Command`, `Event`, `Rejection`, `PlayerView`, `RedactedEvent`,
`EventRedactor`, `Catalog`, `CatalogExporter`). It never reaches into `engine.reduce.*`,
`decide`, or any internal. That single rule is what lets the engine keep churning through its
milestones without breaking the server.
</content>
</invoke>
