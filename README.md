# SC Board Game — Single-Game Server

[![CI](https://github.com/sc-boardgame/server/actions/workflows/ci.yml/badge.svg)](https://github.com/sc-boardgame/server/actions/workflows/ci.yml)
[![CodeQL](https://github.com/sc-boardgame/server/actions/workflows/codeql.yml/badge.svg)](https://github.com/sc-boardgame/server/security/code-scanning)
[![OpenSSF Scorecard](https://api.scorecard.dev/projects/github.com/sc-boardgame/server/badge)](https://scorecard.dev/viewer/?uri=github.com/sc-boardgame/server)
[![Security Rating](https://sonarcloud.io/api/project_badges/measure?project=sc-boardgame_server&metric=security_rating)](https://sonarcloud.io/summary/overall?id=sc-boardgame_server)
[![License](https://img.shields.io/badge/license-AGPL--3.0-blue)](LICENSE)

A thin, stateful HTTP/streaming server that wraps **one** running instance of the
[`rulesEngine`](https://github.com/sc-boardgame/rulesEngine) and exposes it over the network: players connect, submit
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
build` was green at **190 tests, 190 passed, 0 skipped, 0 failed** at P3's original writing,
including every database-backed test run for real against **PostgreSQL 17**. Deployment (G0–G5)
then added env-driven provisioning, injected seat tokens, CORS, the `sc-game-server` Helm chart and
the GitHub→Gitea→Harbor pipeline, taking the green count to **245**. **Iteration 5's engine
catch-up** (pin-forward from `d41ff8f` to `bf6039b` — research/special orders through event-card
effects, M10.2–M11.6) then extended `CommandCodec.REGISTRY` from 48 to 65 entries and fixed a real
`IdCodec` bug (inbound PCollections-typed fields were reconstructed as plain
`ArrayList`/`LinkedHashSet`, which type-checked then threw at the canonical-constructor call — an
HTTP 500, not a 400): `./gradlew build` is now green at **253 tests, 253 passed, 0 skipped, 0
failed**. The container stack
(`Dockerfile` +
`docker-compose.yml`, see "Run with Docker" below) has been built and driven end to end, including a
real restart-resume with a pinned `SCBG_GAME_ID`.

**Update (2026-07-27):** An earlier claim that `rulesEngine`'s `ci/gitea-mirror` was stuck and would
break CI was FALSE — it was measured against the stale GitHub branch, not the actual Gitea mirror.
The mirror is up-to-date and the pinned SHA exists on Gitea. Local and CI builds both work. See
`.engine-ref` for the correction.

Requires a **Java 25 JDK** and the `rulesEngine` sibling checkout (the Gradle composite build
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

### Playing with Brood War

By default Compose runs the **base game** — `Bootstrap.twoPlayerBaseGame`, no expansion, no
variants. To play the *Brood War* expansion instead, set one variable in `.env` and recreate the
service:

```bash
echo 'SCBG_BROODWAR=true' >> .env
docker compose up -d --force-recreate server
```

`docker-compose.yml` assembles that into the `SCBG_RULESET` JSON the server actually reads (the
same shape `POST /admin/bootstrap` accepts and the Helm chart's `game.ruleset` renders), so you
never hand-write it. Variants ride along on the same switch:

```ini
SCBG_BROODWAR=true
SCBG_VARIANTS='"LARGER_GALAXY","RANDOMIZED_FACTIONS"'
```

`SCBG_VARIANTS` holds JSON array *elements* — each `engine.state.Variant` name double-quoted, the
whole value single-quoted so `.env`'s parser keeps the commas.

Three things worth knowing:

- **`SCBG_BROODWAR` is the switch for the whole block.** Setting it at all — to `true` or to
  `false` — moves the container off the built-in default game and onto an explicitly configured
  one. Leave it unset and nothing changes.
- **Roster and seed get pinned with it.** `GameConfig` requires `SCBG_PLAYERS`, `SCBG_RULESET` and
  `SCBG_SEED` to be set together, so Compose defaults the first and last to `player1,player2` and
  `0` as soon as `SCBG_BROODWAR` appears. The seed is *fixed*, so every fresh start deals the same
  galaxy — set `SCBG_SEED` yourself for a different one. Setting `SCBG_PLAYERS` or `SCBG_SEED`
  *without* `SCBG_BROODWAR` is the one combination that fails, with a "partial game configuration"
  error naming all three.
- **A typo fails startup, loudly.** Anything that is not a JSON boolean, or a name that is not a
  real `Variant`, is rejected by name at boot rather than quietly dealing a base game. So are options
  that don't go together or don't fit the number of players (Team Play needs four or six).

Changing the ruleset only affects games this container *provisions*. A game pinned with
`SCBG_GAME_ID` is folded from its journal, whose header already records the ruleset it was created
with — flipping `SCBG_BROODWAR` will not convert an existing game.

## Run on Kubernetes

The server also ships as a **Helm chart**, [`charts/sc-game-server`](charts/sc-game-server) — one
release per game, published to Harbor as an OCI artifact by the pipeline in `.gitea/workflows/`. It
is what the [`manager`](https://github.com/sc-boardgame/manager) instantiates when someone clicks "create game": an Argo CD
`Application` per game, carrying the roster, ruleset, seed and token `Secret` as inline values.

```sh
helm install game-9f3c1a2b oci://ghcr.io/sc-boardgame/charts/sc-game-server \
  --version 0.1.0 -n sc-games -f my-game.yaml
```

Worth knowing before you reach for it:

- **The game comes from the environment.** `SCBG_PLAYERS`, `SCBG_RULESET`, `SCBG_SEED` (set together
  or not at all) provision an arbitrary roster; `SCBG_SEAT_TOKENS` (`player1=<tok>,player2=<tok>`)
  injects seat tokens instead of minting them, which is what lets a player's token survive a
  container restart. `SCBG_CORS_ALLOWED_ORIGINS` turns on CORS for `/api/*` only. With none of them
  set, everything behaves exactly as it always has.
- **Games can have timers.** `SCBG_GAME_ENDS_AT` (an ISO time) stops the game,
  `SCBG_TURN_TIMER='{"seconds":180,"extensions":{"start":2,"max":5,"everyTurns":3}}'` limits the turns. See
  [`docs/api-reference.md`](docs/api-reference.md#clocks).
- **A stored game can be read again.** `SCBG_REPLAY_ONLY=true` with `SCBG_GAME_ID` and the database
  settings starts a server that only answers `GET /admin/replay` for that game.
- **Bug reporting is opt-in.** `SC_BUGREPORT_GITHUB_REPO` (`owner/repo` or the full GitHub URL) and
  `SC_BUGREPORT_GITHUB_TOKEN` (a PAT) turn on `POST /api/bug-report`, which files a GitHub issue
  carrying the reporter's text plus the server's own journal and state. With either unset or blank
  the feature is simply **off**: `GET /api/bug-report/config` reports `{"enabled":false}`, `POST`
  answers `503`, and no credential is held. See
  [`docs/api-reference.md` §7](docs/api-reference.md#7-bug-reporting).
- **The schema is not the chart's job.** Game containers run Flyway `validate`; something has to
  migrate first. That is [`deploy/db-init/`](deploy/db-init), run once per database.
- **Argo CD is not this repo's job either.** The pipeline stops at `helm push`; the manager creates
  and deletes one `Application` per game.

The build order, the decisions behind it and the CI/CD topology are in
[`docs/implementation/deployment/plan.md`](docs/implementation/deployment/plan.md).

## Documents

- [`docs/quickstart.md`](docs/quickstart.md) — get a server running and drive a game against it.
- [`docs/api-reference.md`](docs/api-reference.md) — the network API for building a UI: every
  endpoint, the SSE stream, the JSON encoding of engine types, and auth.
- [`docs/design/`](docs/design/README.md) — the as-built design reference, chapter by chapter.
- [`docs/architecture.md`](docs/architecture.md) — the original architecture plan, with a
  [diagram](docs/architecture-diagram.png).
- [`docs/implementation/plan.md`](docs/implementation/plan.md) — the staged build order (S0–S6)
  and what each phase actually shipped.
- [`docs/implementation/deployment/plan.md`](docs/implementation/deployment/plan.md) — the Helm
  chart, the container-provisioning surface, and the delivery pipeline (G0–G5).
- [`charts/sc-game-server/README.md`](charts/sc-game-server/README.md) — the chart's values
  reference and the five details that fail quietly if they are changed.
- [`summarization.md`](summarization.md) — onboarding guide for AI agents.

## Releasing

Merging release-please's release PR tags the release, and Gitea publishes it. Renovate keeps
`.engine-ref` current through `fix(deps)` PRs. Use conventional commit subjects (`feat:`, `fix:`,
…), or a change never triggers a release. Which release PRs to merge across the repos, and in
which order, is in [the cross-repo release
guide](https://github.com/sc-boardgame/manager/blob/master/docs/releasing.md).

## License

[AGPL-3.0-or-later](LICENSE). Unofficial fan project, not affiliated with Blizzard
Entertainment or Fantasy Flight Games; see [NOTICE](NOTICE).
