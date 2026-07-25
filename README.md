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

## Quickstart

Requires a **Java 24 JDK** and the `rulesEngine` sibling checkout (the Gradle composite build
finds it by walking up ancestor directories — no separate engine build step).

```sh
./gradlew build                 # compiles server + engine, runs the tests
./gradlew run                   # listens on 7070 (or: --args="8080")
```

On startup it prints the game id, one bearer token per seat, and an admin token, pre-provisioned
with a two-player base game:

```sh
curl -s http://localhost:7070/api/health     # {"apiVersion":1,"status":"ok"}
curl -s http://localhost:7070/api/status     # round / phase / current player
```

From there, drive a full game with `curl` following
[`docs/quickstart.md`](docs/quickstart.md) — or point the [`ui-console`](../ui-console) terminal
client (or [`ui-browser`](../ui-browser)) at it.

## Docs

- [`docs/quickstart.md`](docs/quickstart.md) — get a server running and drive a game against it.
- [`docs/api-reference.md`](docs/api-reference.md) — the network API for building a UI: every
  endpoint, the SSE stream, the JSON encoding of engine types, and auth.
- [`docs/design/`](docs/design/README.md) — the as-built design reference, chapter by chapter.
- [`docs/architecture.md`](docs/architecture.md) — the original architecture plan, with a
  [diagram](docs/architecture-diagram.png).
- [`docs/implementation/plan.md`](docs/implementation/plan.md) — the staged build order (S0–S6)
  and what each phase actually shipped.
- [`summarization.md`](summarization.md) — onboarding guide for AI agents.
