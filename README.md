# SC Board Game — Single-Game Server

A thin, stateful HTTP/streaming server that wraps **one** running instance of the
[`rulesEngine`](../rulesEngine) and exposes it over the network: players connect, submit
commands, and stream events for that one game.

## What it solves

The engine is a pure rules library — it has no networking, no persistence, and no notion of a
session or a connected player. This server is what turns it into something playable:

- Owns the authoritative `GameState` for **one** game and threads every command through
  `Engine.reduce` in a single serialized pipeline.
- Accepts commands over HTTP, validates them against `legalCommands`, and returns the resulting
  events or a typed rejection.
- Streams per-player **redacted** event deltas over SSE, with `Last-Event-ID` reconnect/resume.
- Serves bootstrap/reconnect snapshots (`viewFor`) and the static rules catalog.
- Journals every command durably, so a game replays deterministically and survives a restart.

**One game per process, deliberately.** Multiple games, matchmaking, lobbies, and accounts belong
to a future "manager" layer that spawns and routes to servers like this one. Confining this
process to a single game keeps command ordering trivially correct and scaling a matter of
starting more processes.

The server depends on the engine **only through its public facade and sealed public types** —
never `engine.reduce.*` or any internal. That one rule is what lets the engine keep churning
through milestones without breaking the server; a contract test (the "drift alarm") flags new
`Command`/`Event` variants as they appear.

**First version implemented (phases S0–S6 complete), plus PostgreSQL persistence (P1–P3).** A
client can drive a whole game (create → Setup → a full no-combat round) over HTTP, observe a
per-seat-redacted SSE event feed, reconnect via `Last-Event-ID`, and the game is durably journalled
and restart-recoverable — in memory, to a local file, or to a central PostgreSQL database. `./gradlew
build` is green: **190 tests, 190 passed, 0 skipped, 0 failed**, including every database-backed
test run for real against **PostgreSQL 17**. The container stack (`Dockerfile` +
`docker-compose.yml`, see "Run with Docker" below) has been built and driven end to end, including a
real restart-resume with a pinned `SCBG_GAME_ID`.

Requires a **Java 24 JDK** and the `rulesEngine` sibling checkout (the Gradle composite build
finds it by walking up ancestor directories — no separate engine build step).

```sh
./gradlew build                 # compiles server + engine, runs the tests
./gradlew run                   # listens on 7070 (or: --args="8080")
```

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

- [`docs/quickstart.md`](docs/quickstart.md) — get a server running and drive a game against it.
- [`docs/api-reference.md`](docs/api-reference.md) — the network API for building a UI: every
  endpoint, the SSE stream, the JSON encoding of engine types, and auth.
- [`docs/design/`](docs/design/README.md) — the as-built design reference, chapter by chapter.
- [`docs/architecture.md`](docs/architecture.md) — the original architecture plan, with a
  [diagram](docs/architecture-diagram.png).
- [`docs/implementation/plan.md`](docs/implementation/plan.md) — the staged build order (S0–S6)
  and what each phase actually shipped.
- [`summarization.md`](summarization.md) — onboarding guide for AI agents.
