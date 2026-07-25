# SC Board Game — Single-Game Server

A thin, stateful HTTP/streaming server that wraps **one** running instance of the
[`rulesEngine`](../rulesEngine) and exposes it over the network: players connect, submit commands,
and stream events for that one game.

**New here? Start with the [Quickstart](docs/quickstart.md)** — build the project, start a server,
and drive a full game over `curl` in a few minutes.

## What this is

The engine (`rulesEngine`) is a pure, stateless rules library: `reduce` applies a command to a
game state and returns events, `viewFor` renders a player's redacted view, `legalCommands` says
what a seat may do next. It has no networking, no persistence, and no notion of a session.

This server is the thing that turns that library into something playable over the network. It:

- Owns the authoritative `GameState` for **one** game and threads it through `Engine.reduce`.
- Accepts player commands over HTTP, validates them against `legalCommands`, applies them, and
  returns the resulting events (or a typed rejection).
- Streams per-player **redacted** event deltas to connected clients over SSE, with
  reconnect/resume support.
- Serves bootstrap/reconnect snapshots (`viewFor`) and the static rules catalog.
- Journals every command durably, so the game replays deterministically and survives a restart.

**Deliberately out of scope** — deferred to a future "manager" layer that spawns and routes to
servers like this one: running multiple games, matchmaking/lobby, account systems, and
load-balancing across games. This is the dedicated-game-server pattern (a process per match),
and this repo is the unit a manager would orchestrate — not the manager itself.

## Status

**First version implemented (phases S0–S6 complete), plus PostgreSQL persistence (P1–P3).** A
client can drive a whole game (create → Setup → a full no-combat round) over HTTP, observe a
per-seat-redacted SSE event feed, reconnect via `Last-Event-ID`, and the game is durably journalled
and restart-recoverable — in memory, to a local file, or to a central PostgreSQL database. `./gradlew
build` is green: **190 tests, 190 passed, 0 skipped, 0 failed**, including every database-backed
test run for real against **PostgreSQL 17**. The container stack (`Dockerfile` +
`docker-compose.yml`, see "Run with Docker" below) has been built and driven end to end, including a
real restart-resume with a pinned `SCBG_GAME_ID`.

The rules engine it wraps is in active development — **M0–M8 are done** (combat completed during
the server's construction) of M0–M13. When M8 combat landed, the server absorbed it exactly as
designed: the drift alarm (see [ch. 8](docs/design/08-engine-coupling-and-drift.md)) flagged the
new battle commands/events, and a 14-line codec registry extension covered them — no structural
change. Later engine milestones are expected to land the same way.

**Build/run:** requires a Java 24 JDK. `./gradlew build` compiles and tests; `./gradlew run`
starts the server. Engine linkage is a Gradle composite build that locates `../rulesEngine` by
walking up ancestor directories (works from a sibling checkout or a nested worktree).

## Run with Docker

The server also ships as a container, with a `docker-compose.yml` that stands up PostgreSQL
alongside it so the game is durably persisted (`docs/implementation/persistence/plan.md`). This has
been built and run end to end: Postgres reaches healthy, the server connects and migrates, a driven
game is durably recorded, and a pinned `SCBG_GAME_ID` survives a real `docker compose restart`.

**Prerequisite: BuildKit and Compose, not just `docker`.** A machine with `docker` installed is not
guaranteed to have the `buildx` or `compose` CLI plugins — confirm `docker buildx version` and
`docker compose version` both succeed first. Without BuildKit, the build silently falls back to the
legacy builder, which does not read `Dockerfile.dockerignore` at all (a BuildKit-only,
per-Dockerfile ignore-file convention this project relies on to keep the build context small) and
would instead try to read a context-root `.dockerignore` that this repo's layout cannot even commit.

```bash
cd server
cp .env.example .env        # edit POSTGRES_PASSWORD / SCBG_ADMIN_TOKEN if you care
docker compose up --build
```

**Build context is the parent directory, not `server/`.** `settings.gradle.kts` locates the
`rulesEngine` sibling checkout by walking up ancestor directories, so a Docker build whose context
is `server/` alone fails at Gradle configuration time before compiling anything — there is no
ancestor containing `rulesEngine/` to find. `docker-compose.yml` already sets `context: ..` for
you; if you build the image directly rather than through Compose, run it from the parent
directory that holds both `server/` and `rulesEngine/`:

```bash
cd ..    # sc-boardgame/, containing both server/ and rulesEngine/
docker build -f server/Dockerfile -t sc-board-game-server .
```

Once it's up:

- `curl localhost:7070/api/health` — should return `200`.
- **Seat tokens and the admin token print to stdout on startup**, same as running locally — get
  them with `docker compose logs server`.
- `SCBG_GAME_ID` is deliberately left unset by `docker-compose.yml`: the server provisions a
  **fresh game every time it starts** with no id pinned (persistence plan.md §5, standalone path).
  Combined with `restart: unless-stopped`, that means a crash produces a *new* game, not a resumed
  one — the old game's rows are still sitting in the `pgdata` volume, but nothing points a new
  process back at them. This is expected behavior, not data loss. To resume the *same* game across
  restarts, pin `SCBG_GAME_ID` to a fixed UUID in `.env` (the id a first run prints at startup
  works) before restarting the `server` service.
- `docker compose down && docker compose up` keeps your data — it lives in the `pgdata` named
  volume, not in the container's writable layer. `docker compose down -v` deletes it.

## Documents

- [`docs/api-reference.md`](docs/api-reference.md) — the network API reference for building a UI: every HTTP endpoint, the SSE event stream and its `Last-Event-ID` reconnect, the JSON encoding of engine types, and auth.
- [`docs/quickstart.md`](docs/quickstart.md) — get a server running and drive a game against it.
- [`docs/design/`](docs/design/README.md) — the as-built design reference, chapter by chapter
  (concurrency, serialization, HTTP API, observe/reconnect, persistence, auth, engine coupling,
  build layout, testing).
- [`docs/architecture.md`](docs/architecture.md) — the original architecture plan: process/concurrency
  model, the serialization boundary, the endpoint surface, event streaming and resumption,
  persistence, security, and how it stays decoupled from the moving engine. Includes a
  [detailed architecture diagram](docs/architecture-diagram.png).
- [`docs/implementation/plan.md`](docs/implementation/plan.md) — the staged build order: milestones
  S0–S6, the hurdles each one clears, and the exit criterion that says it's done. Each phase doc
  under [`docs/implementation/phases/`](docs/implementation/phases/) carries an "As implemented"
  note recording what actually shipped.
- [`summarization.md`](summarization.md) — onboarding guide for AI agents working on this codebase.

## Why one game per process

1. **It matches the engine's own boundary.** The engine is deliberately a pure, stateless
   function library with no networking, persistence, or session concept — see
   `rulesEngine/docs/architecture.md` §1. A single-game server is exactly the "authoritative core
   of a multiplayer server" the engine says it was built to be wrapped by.
2. **One-game-per-process keeps the hard part trivial.** The engine's authority model requires
   commands to be applied in a single, well-defined order against one authoritative state.
   Confining a server to one game means that ordering is a single in-process serialized pipeline —
   no distributed consensus, no cross-game contention, no shared mutable state. Scaling is a
   *manager* concern (spawn more processes), not a rewrite of this server.
3. **It defers the messy, still-undesigned pieces.** Multi-session lifecycle, auth, and
   matchmaking depend on product decisions that don't exist yet. Pushing them up into a later
   manager keeps this layer small, testable, and stable while the engine underneath it is still
   changing week to week.

**Known risks/open questions** (detailed in [`docs/implementation/plan.md`](docs/implementation/plan.md)):

- The engine defines **no wire format** for commands/events/views (only the catalog has a JSON
  exporter). That serialization boundary is net-new work this server owns, and it must track a
  moving `Command`/`Event` sealed hierarchy. Mitigated with reflection-driven outbound
  serialization (the engine's own `CatalogExporter` precedent) so new event variants serialize
  with zero server changes.
- There is **no spectator viewpoint** in the engine's redaction — `viewFor`/`EventRedactor` are
  strictly per-`PlayerId`. Pure observers need either a small engine addition or an interim
  public-only projection.
- The command/event surface is **already large and still growing**: as of engine M8.1 there are
  **26 `Command` variants and 54 `Event` variants**, added at nearly every milestone. The sealed-
  subtype contract test (the engine-drift alarm) is installed early to catch this as it grows.

## Relationship to the engine

This server depends on the engine **only through its public facade and sealed public types**
(`engine.Engine`, `Command`, `Event`, `Rejection`, `PlayerView`, `RedactedEvent`,
`EventRedactor`, `Catalog`, `CatalogExporter`). It never reaches into `engine.reduce.*`,
`decide`, or any internal. That single rule is what lets the engine keep churning through its
milestones without breaking the server.
