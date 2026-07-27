# 1. Overview & scope

## What this server is

A thin, stateful HTTP/streaming server that wraps **exactly one** instance of the
[`rulesEngine`](../../../rulesEngine) and exposes web endpoints to **control** it (submit commands)
and **observe** it (stream per-player redacted events, fetch snapshots). The process's identity *is*
the game's identity: one OS process hosts one game, start to finish.

The engine is a pure, deterministic function library — `reduce(state, command)`,
`viewFor(state, player)`, `legalCommands(state, player)` — with no networking, persistence, session,
or identity concept. This server is the wrapper the engine was designed to be embedded in: it owns
the authoritative `GameState`, threads it through `reduce`, serializes the typed values to JSON,
streams redacted deltas, and persists a re-foldable journal.

## In scope

- Own the authoritative `GameState` for one game and apply commands in a single total order.
- Accept player commands over HTTP, hand them to the engine, and return the resulting redacted
  events (or a typed rejection).
- Stream per-player **redacted** event deltas (the observe channel) with resumable ordering.
- Serve bootstrap/reconnect snapshots (`PlayerView`) and the static catalog.
- Durably journal the game so it survives a restart, and provision a fresh game on demand.

## Explicitly out of scope (a future "manager" layer owns these)

- Spinning up / tearing down *multiple* games. This server *is* one game.
- Matchmaking, lobby, game-creation UX, account systems.
- Routing / connection fan-out across many games, load balancing, discovery.

The topology is the **dedicated-game-server pattern**: a manager spawns one of these per match,
hands it its parameters (`{players, ruleset, seed}`) and mints its seats, and routes players to its
address. When the game ends, the process is reaped. This document designs the unit the manager
orchestrates, and nothing more.

## The deployment model, concretely (ch. 6, 9)

The persistence work (P1–P3) turns the paragraph above from an aspiration into a real, if
not-yet-executed, shape:

- **Each session is a short-lived container** holding exactly one `GameHost` (unchanged from the
  paragraph above) — but the container itself has **no durable local disk**. Durability lives
  **outside** the container, in a central PostgreSQL database (`persistence.PostgresJournal` +
  `GameRegistry`, ch. 6).
- **A manager provisions a `game` row** (metadata, the re-foldable `{players, ruleset, seed}`, an
  `epoch` fencing counter, and a `status`) before a container ever starts, and hands the container
  that row's id via `SCBG_GAME_ID`. The container acquires a lease on it, folds whatever command
  history already exists, and serves.
- **Container restart is the ordinary way a game continues, not an exceptional recovery path.**
  Resuming after a crash is *the same startup sequence* as a fresh start with an existing
  `SCBG_GAME_ID` — there is no separate "recovery mode." A manager that decides a container died
  just starts a replacement with the identical id; the `epoch` bump fences out the old one if it
  turns out to still be alive.
- **The standalone/dev path still exists**: with no `SCBG_GAME_ID`, a container provisions its own
  `game` row and starts empty — what `docker compose up` does, and what keeps the server usable
  with no manager at all.

This model is **implemented and exercised, both at the test level and the container level**: the
full database-backed test suite runs and passes against real PostgreSQL 17 (the full suite is
**256 tests, 256 passed, 0 skipped, 0 failed** as of engine `e16f7ae`'s gap-fix catch-up; it was
253/253/0 at Iteration 5's M10.2–M11.6 catch-up and 190/190/0 at P3's original writing — the latest
growth is three `CommandCodecRoundTripTest` additions pinning `PlacePlanet.Attachment`'s renamed
`existingPlanetPrintedSide` wire key, not new persistence work), and the container stack itself was
built and run end to end — Compose bringing up Postgres
plus the server, a real 40-command game driven over HTTP and durably recorded, and restart-resume
via a real `docker compose restart` with a pinned `SCBG_GAME_ID` (epoch incremented, no duplicate
rows) — see ch. 6's and ch. 9's "Known limits" for the narrower things that remain genuinely open.
The in-memory, single-process model this chapter otherwise describes remains fully exercised and is
`SCBG_PERSISTENCE`'s default.

## The engine boundary — what we get, what we build

The engine gives us five guarantees the server leans on:

- **`reduce` is pure and deterministic.** All randomness flows through a seeded `Rng` carried *in*
  `GameState`. The same `{players, ruleset, seed}` + command log always re-folds to the same state.
- **`GameState` is immutable and `Serializable`**, built on structure-sharing persistent collections
  (PCollections). Snapshots are cheap; consecutive states share structure.
- **Events are the observe channel.** Every `reduce` emits typed `Event` deltas expressive enough to
  drive a client UI. The steady-state feed is *redacted* events.
- **Redaction is centralized and per-player** (`EventRedactor.redact`, `viewFor`) — one "who can see
  what" mechanism, so the event feed and the snapshot can't drift apart.
- **Validation is `legalCommands`.** A command is legal iff the engine offers it; otherwise `reduce`
  returns a typed `Rejection` citing the governing `RuleId`.

The engine deliberately does **not** provide four things — and they are precisely this server's job:

1. **State ownership / lifetime.** Something must hold the current `GameState`, feed it into `reduce`,
   and keep the result. That is `GameHost` (ch. 2).
2. **A wire format** for `Command`/`Event`/`RedactedEvent`/`PlayerView`/`Rejection`. Only the *catalog*
   has a JSON exporter. Defining the JSON boundary is the server's largest net-new subsystem (ch. 3).
3. **Networking, sessions, identity, auth.** `PlayerId` is just a leader name; there is no notion of a
   connection, a seat, or a token. The server adds the thinnest layer (ch. 7).
4. **Wire-level provisioning.** Game *creation* exists in-JVM (`GameState.newGame`), but turning an
   HTTP request into a `newGame` call, minting seats, and exposing Setup over the wire is the
   server's (ch. 6, 7).

Everything in this folder is the server filling exactly those four gaps — and nothing more.

## The relay principle

The server **relays, never re-derives.** It never recomputes game logic from state diffs, never
re-implements legality, and never re-implements "what is public." It forwards redacted events, passes
`legalCommands` straight through, and calls `EventRedactor`/`viewFor` for redaction. New game facts
(combat, Brood War, later engine milestones) show up as new events/commands automatically; the
server's job is to *transport* them, not understand them. This is what lets the engine keep churning
through its milestones without breaking the server — see [ch. 8](08-engine-coupling-and-drift.md).

## Combat, research, and event cards (engine state today)

Engine **M11.6 is complete** — combat (M8), combat abilities (M9), research/special orders (M10),
and event-card effects (M11) all landed during the server's construction. The server models none of
these rules itself — it relays whatever the engine emits — so absorbing each milestone was exactly
the codec extension the design predicted: the drift alarm flagged every new command/event, and the
one command registry grew from 26 to 65 entries (40 at M8, 48 at M9, 52 at M10.4, 65 at M11.6) with
no structural change (ch. 3, 8). M11 also introduced the first inbound `org.pcollections`-typed
fields, which needed one small `IdCodec` addition (convert by raw type ahead of the generic
`Collection` branch) rather than a structural one — see [ch. 3](03-serialization-codec.md). Later
engine milestones (Brood War, variants) arrive the same way — most recently a small, standalone,
post-M11.6 gap-fix pass (engine `e16f7ae`) that absorbed with zero production changes: two roster
additions (`RedactedEvent.WorkerMovedToUnavailablePool`, `Rejection.UnitAlreadyMovedThisOrder`) and
a nested-record rename/re-semantics inside `PlacePlanet.Attachment` (`existingSide` →
`existingPlanetPrintedSide`, compass direction → printed connector side) that the generic codec
picked up for free — see [ch. 3](03-serialization-codec.md).
