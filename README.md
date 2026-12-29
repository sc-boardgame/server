# StarCraft: The Board Game server

[![CI](https://github.com/sc-boardgame/server/actions/workflows/ci.yml/badge.svg)](https://github.com/sc-boardgame/server/actions/workflows/ci.yml)
[![CodeQL](https://github.com/sc-boardgame/server/actions/workflows/codeql.yml/badge.svg)](https://github.com/sc-boardgame/server/security/code-scanning)
[![OpenSSF Scorecard](https://api.scorecard.dev/projects/github.com/sc-boardgame/server/badge)](https://scorecard.dev/viewer/?uri=github.com/sc-boardgame/server)
[![Security Rating](https://sonarcloud.io/api/project_badges/measure?project=sc-boardgame_server&metric=security_rating)](https://sonarcloud.io/summary/overall?id=sc-boardgame_server)
[![License](https://img.shields.io/badge/license-AGPL--3.0-blue)](LICENSE)

The game server for a digital version of *StarCraft: The Board Game* and its *Brood War* expansion.
It runs one game with the [`rulesEngine`](https://github.com/sc-boardgame/rulesEngine) and lets
players join it over HTTP.

- Players send moves over HTTP and receive events live over server-sent events (SSE).
- Each player only receives what they are allowed to see.
- Every move is saved, to memory, a file or PostgreSQL, so a stored game survives a restart and can
  be replayed.
- One process runs exactly one game. To host several games, start several servers.

The project is split into [`rulesEngine`](https://github.com/sc-boardgame/rulesEngine) (the
rules), [`server`](https://github.com/sc-boardgame/server) (runs one game),
[`ui-browser`](https://github.com/sc-boardgame/ui-browser) and
[`ui-console`](https://github.com/sc-boardgame/ui-console) (the clients) and
[`ai`](https://github.com/sc-boardgame/ai) (computer players).

## Getting started

You need a Java 25 JDK and a checkout of `rulesEngine` next to this one:

```sh
git clone https://github.com/sc-boardgame/rulesEngine
git clone https://github.com/sc-boardgame/server
cd server
./gradlew run           # listens on port 7070, or use --args="8080"
```

The server starts a two-player base game and prints a token for each player and an admin token.
Enter the player tokens in [`ui-browser`](https://github.com/sc-boardgame/ui-browser) or
[`ui-console`](https://github.com/sc-boardgame/ui-console) to play, or follow the
[quickstart](docs/quickstart.md) to play with `curl`.

`./gradlew build` compiles everything and runs the tests; the database tests need Docker. The
engine version this server is tested with is in [`.engine-ref`](.engine-ref). If Gradle doesn't find
your JDK, add `org.gradle.java.installations.paths=/path/to/jdk-25` to
`~/.gradle/gradle.properties`.

## Run with Docker

Docker Compose starts the server together with PostgreSQL. It needs BuildKit and the same two
checkouts next to each other:

```sh
cp .env.example .env    # change the passwords
docker compose up --build
docker compose logs server      # shows the player tokens
```

Each start creates a new game. To continue the same game after a restart, set `SCBG_GAME_ID` in
`.env` to the game id printed at startup. For *Brood War*, set `SCBG_BROODWAR=true`;
[`.env.example`](.env.example) explains this and the optional rules.

To build only the image, run this from the directory that holds both checkouts:

```sh
docker build -f server/Dockerfile -t sc-board-game-server .
```

## Configuration

The server is configured with environment variables. All of them are optional.

| Variable | Purpose |
|---|---|
| `SCBG_PORT` | Port to listen on (default `7070`) |
| `SCBG_PLAYERS`, `SCBG_RULESET`, `SCBG_SEED` | Players, rules and random seed of the game; set all three or none |
| `SCBG_GAME_ID` | Creates the game with this id, or continues it if it is already stored |
| `SCBG_SEAT_TOKENS`, `SCBG_ADMIN_TOKEN` | Fixed tokens instead of generated ones |
| `SCBG_PERSISTENCE`, `SCBG_DB_URL`, `SCBG_DB_USER`, `SCBG_DB_PASSWORD`, `SCBG_DB_MIGRATE` | Where games are stored |
| `SCBG_CORS_ALLOWED_ORIGINS` | Websites that may call `/api/*` |
| `SCBG_GAME_ENDS_AT`, `SCBG_TURN_TIMER` | [Time limits](docs/api-reference.md#clocks) for the game and for turns |
| `SCBG_REPLAY_ONLY` | Only serves the replay of a stored game |
| `SC_BUGREPORT_GITHUB_REPO`, `SC_BUGREPORT_GITHUB_TOKEN` | Turns on [in-game bug reports](docs/api-reference.md#7-bug-reporting) |

## Run on Kubernetes

The Helm chart [`charts/sc-game-server`](charts/sc-game-server) installs one game per release. Its
[README](charts/sc-game-server/README.md) describes the values. The database schema has to be
created once beforehand, see [`deploy/db-init`](deploy/db-init).

```sh
helm install my-game charts/sc-game-server -f my-game.yaml
```

## Documentation

- [`docs/quickstart.md`](docs/quickstart.md): start a server and play a game with `curl`.
- [`docs/api-reference.md`](docs/api-reference.md): every endpoint, the event stream and the JSON
  format. Start here to write a client.
- [`docs/design/`](docs/design/README.md): how the server works, chapter by chapter.
- [`docs/architecture.md`](docs/architecture.md): the original design and its reasons.

## Contributing

Bug reports and pull requests are welcome; start with [CONTRIBUTING.md](CONTRIBUTING.md). Report
security problems privately, as described in [SECURITY.md](SECURITY.md).

## License

[AGPL-3.0-or-later](LICENSE). This is an unofficial fan project, not affiliated with Blizzard
Entertainment or Fantasy Flight Games. Game artwork, card text and rules belong to their owners
and are not covered by the license; see [NOTICE](NOTICE).
