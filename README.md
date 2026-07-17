# SC Board Game — Single-Game Server (design draft)

A thin, stateful HTTP/streaming server that wraps **one** instance of the
[`rulesEngine`](../rulesEngine) and exposes modern web endpoints to **control** (submit
commands) and **observe** (stream redacted events, fetch snapshots) that single game.

> **Status: design draft only.** No code yet. This folder currently holds the architecture
> plan, not an implementation. The rules engine it wraps is itself in active development
> (currently around M5 of M0–M13), so this plan targets the *stable* parts of the engine's
> public contract and is explicit about what will move.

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
- There is **no real game setup yet** (engine M6). Until then, a game can only be bootstrapped
  from a hand-built fixture or a loaded serialized `GameState`. The "create game" seam is a
  placeholder the manager will drive later.

## Documents

- [`docs/architecture.md`](docs/architecture.md) — the full server architecture plan:
  process/concurrency model, the serialization boundary, the endpoint surface, event streaming
  and resumption, persistence, security, and how it stays decoupled from the moving engine.
  Includes a [detailed architecture diagram](docs/architecture-diagram.png).

## Relationship to the engine

This server depends on the engine **only through its public facade and sealed public types**
(`engine.Engine`, `Command`, `Event`, `Rejection`, `PlayerView`, `RedactedEvent`,
`EventRedactor`, `Catalog`, `CatalogExporter`). It never reaches into `engine.reduce.*`,
`decide`, or any internal. That single rule is what lets the engine keep churning through its
milestones without breaking the server.
</content>
</invoke>
