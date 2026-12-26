# Quickstart — spin up a game server and drive a game

This walks you from a fresh checkout to a running server you can drive a whole game against over
HTTP. For the design behind it, see [`design/`](design/README.md); for the endpoint reference, see
[`design/04-http-api.md`](design/04-http-api.md).

## Prerequisites

- **Java 25 JDK**, discoverable by Gradle's toolchain detection (auto-download is off in this
  workspace, so a JDK must already be installed; point Gradle at it via
  `org.gradle.java.installations.paths` in `~/.gradle/gradle.properties` if needed).
- The **`rulesEngine` sibling repo** present next to `server/` (the build finds it by walking up
  ancestor directories). No separate engine build/publish step — the composite build compiles it.
- `curl` and (optionally) `jq` for the examples below.

## 1. Build

```bash
cd server
./gradlew build          # compiles server + engine (composite build) and runs the test suite
```

A green build means the engine resolved and every layer (pipeline, codec, HTTP, SSE, durability) is
working.

## 2. Start the server

```bash
./gradlew run                 # listens on 7070
# or choose a port:
./gradlew run --args="8080"
```

**Or, with Docker Compose** (server + PostgreSQL, durable across restarts):

```bash
cd server                     # docker-compose.yml lives here
cp .env.example .env
docker compose up --build     # listens on 7070; Postgres data lives in the pgdata volume
```

Building the image directly (not through Compose) has one hard rule: **the build context must be
the parent directory**, not `server/`. `server/settings.gradle.kts` finds the `rulesEngine`
sibling checkout by walking up ancestor directories; a build whose context is `server/` alone has
no ancestor containing `rulesEngine/` to find, and fails at Gradle configuration time before
compiling a line:

```bash
cd ..                                        # sc-boardgame/, holding both server/ and rulesEngine/
docker build -f server/Dockerfile -t sc-board-game-server .
```

`docker-compose.yml` already sets `context: ..` so `docker compose up` gets this right without
you thinking about it. The rest of this walkthrough works identically against either the
`./gradlew run` server or the Compose one — get seat/admin tokens from `docker compose logs
server` instead of your own terminal. One Compose-specific note: `SCBG_GAME_ID` is left unset, so
every `docker compose up` (or a crash-triggered `restart: unless-stopped`) provisions a **fresh**
game rather than resuming the last one — see `README.md`'s "Run with Docker" section to pin a game
id instead.

On startup it prints the game id, one bearer token per seat, and the admin token:

```
sc-board-game-server: listening on port 7070
game id: cd8293cc-1862-4854-bfdd-633cbbbb80e8
seat token for "player1": wImw_nh8BBCWEjbLPQxf29uZ3TnPhUEvMNs-Kc8zYDs
seat token for "player2": ddlxDGgccCkhYbuuYHld5x-wDhY78WndyE1oVlw4n20
admin token (X-Admin-Token): mRkNRSzY-iMMISTl-FXYg1gA7UkeHDi-CQleXIrPWu4
```

The server starts **pre-provisioned** with a two-player base game (`player1`, `player2`). Copy the two
seat tokens — they're how a client authenticates as each player. Stop the server with `Ctrl+C` (if a
stray process lingers, `pkill -f ServerMain`).

> Prefer to provision the game yourself (custom players/seed)? Skip the pre-provisioned game and use
> `POST /admin/bootstrap` — see [§7](#7-provision-your-own-game-admin) below.

Set up shell variables for the rest of the walkthrough:

```bash
BASE=http://localhost:7070
P1=<player1 token>        # paste from startup output
P2=<player2 token>
```

## 3. Sanity-check the read endpoints

```bash
curl -s $BASE/api/health                                   # {"apiVersion":1,"status":"ok"}
curl -s $BASE/api/meta            | jq                      # game id, players, ruleset (never any token)
curl -s $BASE/api/status          | jq                      # {"round":..,"phase":"SETUP","currentPlayer":..}
curl -s $BASE/api/catalog         | jq '.schemaVersion'     # 34 — the static rules catalog
```

## 4. See what you can legally do

The engine is the authority on legality; the server relays it. Ask for the current seat's legal
commands (the viewpoint comes from the token, not a query param):

```bash
curl -s -H "Authorization: Bearer $P1" $BASE/api/legal-commands | jq
```

You'll get something like (early in Setup):

```json
{ "apiVersion": 1, "commands": [ { "@type": "ChooseFaction", "player": "player1", "faction": "TERRAN" }, ... ] }
```

**Each element of `commands` is a ready-to-submit command** — that is the intended way to drive the
game: read `legal-commands`, pick one, POST it back verbatim.

## 5. Submit a command

Take one command object from `legal-commands` and POST it as the request body. You may only act as
your own seat (a command whose `player` isn't your token's seat is a `403`):

```bash
curl -s -X POST -H "Authorization: Bearer $P1" -H "Content-Type: application/json" \
  -d '{"@type":"ChooseFaction","player":"player1","faction":"TERRAN"}' \
  $BASE/api/commands | jq
```

Success returns the redacted events your command produced, each with its global `seq`:

```json
{ "apiVersion": 1, "events": [ { "seq": 1, "event": { "@kind": "FactionChosen", "...": "..." } } ] }
```

Failure modes: `400` malformed body, `401` bad/missing token, `403` acting as another player, `422` +
a `rejection` (with its governing `RuleId`) when the move is against the rules.

### Driving the whole game

Loop this: `GET /api/status` to see whose turn it is → `GET /api/legal-commands` for that seat → POST
one command → repeat. Setup is command-driven (faction choice, planet/base placement, z-axis routes,
starting forces), then a full no-combat round plays out. When it's the other player's turn, use `$P2`.
(This is exactly what the server's own `HttpServerTest` does programmatically.)

## 6. Observe the live event feed (SSE)

Each seat can stream the redacted event deltas as they're committed — the same events, redacted for
that seat, in global `seq` order:

```bash
curl -N -H "Authorization: Bearer $P1" $BASE/api/events
```

You'll see a stream of:

```
id: 7
data: {"apiVersion":1,"seq":7,"event":{"@kind":"OrderPlaced","...":"..."}}
```

Two different seats see legitimately different projections of the same `seq` (each hides the other's
hidden info). To **bootstrap or reconnect**: fetch a snapshot first, then resume the stream from its
watermark —

```bash
curl -s -H "Authorization: Bearer $P1" $BASE/api/view | jq '.seq'   # the watermark to resume from
```

An `EventSource`/SSE client automatically sends `Last-Event-ID: <last seq>` on reconnect; the server
replays exactly the events you missed, then continues live (or, if you're too far behind, sends an
`event: bootstrap-required` frame telling you to re-fetch `/api/view`). See
[`design/05-observe-and-reconnect.md`](design/05-observe-and-reconnect.md).

## 7. Provision your own game (admin)

Instead of the pre-provisioned game, a manager/operator can create one with chosen players, ruleset,
and seed. This is admin-gated with the `X-Admin-Token`:

```bash
ADMIN=<admin token from startup>
curl -s -X POST -H "X-Admin-Token: $ADMIN" -H "Content-Type: application/json" \
  -d '{"players":["raynor","kerrigan"],"ruleset":{"broodWar":false,"variants":[]},"seed":4242}' \
  $BASE/admin/bootstrap | jq
```

The response returns the fresh game's id and **new seat tokens** — the manager seam that hands a game
its seats:

```json
{ "apiVersion": 1, "gameId": "...", "players": ["raynor","kerrigan"],
  "seats": [ { "player": "raynor", "token": "..." }, { "player": "kerrigan", "token": "..." } ] }
```

Force a durable snapshot (a fold-shortcut cache; the journal remains the source of truth):

```bash
curl -s -X POST -H "X-Admin-Token: $ADMIN" -H "Content-Type: application/json" \
  -d '{"file":"/tmp/game.snapshot"}' $BASE/admin/snapshot | jq
```

> **Note:** after `/admin/bootstrap` hot-replaces the game, `POST /api/commands` and the read
> endpoints follow the new game immediately, but `GET /api/view` and the SSE feed still observe the
> game that was live at startup until the process restarts (a documented follow-up). For the normal
> flow — provision once, then play — this doesn't arise.

## 8. File a bug report (optional — off by default)

The server can turn a player's freetext into a GitHub issue carrying the whole game. **It is off
unless you configure it**, which is how every dev loop and the whole test suite run. Ask first:

```bash
curl -s $BASE/api/bug-report/config | jq
# { "apiVersion": 1, "enabled": false, "maxTextChars": 8000, "maxRequestBytes": 131072 }
```

`enabled:false` ⇒ a client should hide its Bugreport tab, and `POST /api/bug-report` answers `503`.
To turn it on, set both variables before starting the server:

```bash
export SC_BUGREPORT_GITHUB_REPO=acme/widgets            # or https://github.com/acme/widgets
export SC_BUGREPORT_GITHUB_TOKEN=<a GitHub PAT with issue-write on that repo>
./gradlew run
```

Then:

```bash
curl -s -X POST -H "Content-Type: application/json" \
  -d '{"text":"The board goes blank right after Execute.",
       "client":{"appVersion":"1.4.2","seat":"raynor"},
       "eventLog":["[12] OrderPlaced raynor"]}' \
  $BASE/api/bug-report | jq
# { "apiVersion": 1, "url": "https://github.com/acme/widgets/issues/57", "number": 57 }
```

No token is required (a bug report matters most when your seat token is the thing that broke), but
sending `Authorization: Bearer $P1` attributes the issue to that seat. The issue carries the
freetext, the client's log (labelled as *that seat's redacted view*) and — the point of the whole
thing — the **server's full, unredacted** `GameState` and raw event journal. Body cap 128 KiB,
freetext cap 8 000 characters, 5 reports per client per 10 minutes.

> **A filed issue spoils the game.** Full unredacted state means every player's hand, the decks and
> the RNG. That is deliberate — a report showing only the reporter's own view usually cannot
> diagnose the bug it is about — and the issue says so in its first line. Point
> `SC_BUGREPORT_GITHUB_REPO` at a tracker the players cannot read if that matters to you.

> **Careful with the token.** It is a real credential for a real account, and anyone who can reach
> this server can cause an issue to be created with it. The server never returns it, logs it, or puts
> it in an issue — but scope the PAT to the one repository that is meant to receive reports.

Full field reference: [`api-reference.md` §7](api-reference.md#7-bug-reporting).

## Durability at a glance

Every committed command is appended to a re-foldable journal seeded from `{players, ruleset, seed}`, so
the whole game (Setup shuffles included) replays deterministically from `GameState.newGame` + the log.
A restart rebuilds the identical state from the journal; snapshots are an optional cache, never the
source of truth. See [`design/06-persistence-and-durability.md`](design/06-persistence-and-durability.md).

## Where to go next

- **Endpoint reference:** [`design/04-http-api.md`](design/04-http-api.md)
- **How it all fits together:** [`design/README.md`](design/README.md)
- **Working on the code (AI agents or humans):** [`../summarization.md`](../summarization.md)
