# S3 — HTTP control + reads

> Phase 3 of the [server implementation plan](../plan.md). Depends on S1, S2.
> The game becomes drivable over the wire.

## Goal

A client can drive a whole game over HTTP: create → play Setup → play a full no-combat round.
This phase adds the framework, the control endpoint, the read endpoints, and the thinnest possible
seat authorization.

## Depends on / unblocks

- **Depends on:** S1 (`GameHost.submit`/reads), S2 (codec).
- **Unblocks:** S4 (SSE lives in the same framework), S5, S6 (admin endpoints).

## Engine surface touched

Only via `GameHost` (S1) and the codec (S2). `Engine.legalCommands(state, player)` is relayed
verbatim through `GameHost.legalCommands(player)` — the server never re-derives legality.

## Endpoints ([architecture §8](../../architecture.md#8-endpoint-surface-first-draft))

| Method & path | Handler behavior | Responses |
|---|---|---|
| `POST /api/commands` | auth token → `PlayerId`; assert `command.player() == that PlayerId`; decode (S2); `GameHost.submit` | `200` + caller's redacted events (with `seq`s); `400` malformed; `403` wrong player; `409`/`422` + `Rejection` JSON (incl. `RuleId`) when the engine refuses |
| `GET /api/legal-commands` | `GameHost.legalCommands(seat)` → codec | `200` + array of encoded commands (M4.5 caveat: one canonical payment per candidate, not the full payment space) |
| `GET /api/status` | `GameHost.status()` | `200` round/phase/current-player, derived from `flow.stack()` |
| `GET /api/catalog` | `CatalogExporter.toJson(catalog)` | `200`, immutable/cacheable, carries `schemaVersion` |
| `GET /api/health` | trivial liveness/readiness | `200` |
| `GET /api/meta` | game id, seats/players, ruleset, `apiVersion` | `200`, non-secret |

## Tasks

1. **`ServerMain.java`** — construct one `GameHost` (from `Bootstrap`), wire a **Javalin** app
   ([plan §7 decision 1](../plan.md#7-open-decisions-to-make-before-s0)), register handlers, start
   listening. Framework code stays in `http/`+`stream/` only; `host/`+`codec/` stay framework-agnostic.
2. **`auth/Seats.java`** — at bootstrap, mint one opaque bearer token per `PlayerId`
   ([architecture §6](../../architecture.md#6-identity-seats-and-authorization)). `resolve(token) →
   Optional<PlayerId>`. This is the **only** authz rule that matters here: a token authorizes acting
   *as its player* and selects the viewpoint — nothing else. Keep it behind an interface so a manager
   can later swap in signed/short-lived tokens without touching handlers
   ([plan Hurdle 5](../plan.md#3-hurdles-and-which-milestone-clears-each)).
3. **`http/CommandHandler.java`** — the `POST /api/commands` pipeline
   ([architecture §2.3](../../architecture.md#23-the-command-pipeline-end-to-end)): resolve token
   (else `401`), decode body (else `400`), assert `command.player()` equals the seat's player (else
   `403`), `GameHost.submit`, then map `SubmitResult.Accepted` → `200` + encoded caller events, or
   `SubmitResult.Refused` → `409`/`422` + encoded `Rejection`. Decide the refusal status code once
   (recommend `422 Unprocessable Entity` for a rule refusal; reserve `409` for a genuine
   state-conflict if one ever arises).
4. **`http/ReadHandlers.java`** — `legal-commands`, `status`, `meta`, `health`, and `catalog`
   (delegating to `CatalogJson`). All read-only, off the lock-free read path.

## Tests to write

- **End-to-end HTTP drive:** with two seat tokens, over HTTP only, create a game and drive it from
  `newGame` through Setup and a full no-combat round (issue commands chosen from
  `GET /api/legal-commands`). Assert the round completes.
- **Authorization:** a command whose `player()` isn't the token's player → `403`; a missing/invalid
  token → `401`.
- **Malformed body** → `400` (not a `500`, not a partial command).
- **Refusal:** an illegal-but-well-formed command → `422` + a `Rejection` body carrying the governing
  `RuleId`.
- **`status`/`meta`/`catalog`** return well-formed JSON; `catalog` carries `schemaVersion`.

## Exit checklist

- [ ] Two-seat client drives a full game from `newGame` through Setup and a no-combat round over HTTP.
- [ ] `403` on acting as another player; `401` on bad token; `400` on malformed body; `422` + `RuleId`
      on engine refusal.
- [ ] `legal-commands`/`status`/`catalog`/`meta`/`health` all respond correctly.
- [ ] The viewpoint is always taken from the token, never a spoofable query param.

## Notes

- **Spectator viewpoint** ([architecture §6.1](../../architecture.md#61-the-spectator-problem-open-question),
  [plan Hurdle 5](../plan.md#3-hurdles-and-which-milestone-clears-each)): ship **player-only** now,
  but reserve a `spectator` value in the wire contract (a viewpoint parameter that today only accepts
  a real seat). Do **not** build the fragile interim public-only projection; pursue the engine's
  public-redaction addition separately.
- Combat is stubbed in the engine (M7.3 auto-win); a game driven here plays a full no-combat round
  and auto-resolves any Mobilize-into-enemy. Nothing in this phase models that — it just relays.

---

## As implemented (S3 — done)

Shipped in commit "S3: HTTP control + reads over Javalin, minimal seat auth". `./gradlew build`
green; 50 tests (14 new). Facade ban intact (`io.javalin..` already allow-listed).

- **Javalin 7.2.2 routing correction (important):** `Javalin` no longer implements the routing
  interface, so `app.get(...)`/`app.post(...)`/`app.exception(...)` chained off the instance **do not
  exist**. Register routes and exception handlers via `JavalinConfig.routes` (a
  `JavalinDefaultRoutingApi`) inside `Javalin.create(config -> { config.routes.get(...); ... })`.
  Everything else (`ctx.status/json/body/header/contentType`, `app.start/port/stop`,
  `Handler.handle(Context) throws Exception`) matched the older-version assumptions.
- **`PlayerId` accessor is `.leader()`** (`record PlayerId(String leader)`), not `.name()`.
- **`actorOf`** lives in `auth/CommandActor` (authz concern, zero HTTP deps): scans
  `getRecordComponents()` for the `player` component. `host/` and `codec/` stay framework-agnostic;
  all Javalin code is confined to `http/`.
- **Endpoint JSON shapes** (every envelope carries `"apiVersion":1`):
  - `POST /api/commands` request: bare `CommandCodec` shape, e.g.
    `{"@type":"PlaceOrder","player":"raynor","type":"BUILD","planet":"…"}`.
  - `200`: `{"apiVersion":1,"events":[{"seq":7,"event":{"@kind":…}}, …]}` — flat envelope, one
    top-level `apiVersion` (the per-delivery `OutboundJson.eventEnvelope` shape is reserved for S4 SSE).
  - `422`: `OutboundJson.rejectionEnvelope` → `{"apiVersion":1,"rejection":{"@kind":…,"rule":"REGR_BG_140"}}`
    (the `RuleId` is on a component named `rule`).
  - `400`/`401`/`403`: `{"apiVersion":1,"error":"<message>"}`.
  - `GET /api/legal-commands`: `{"apiVersion":1,"commands":[<bare Command JSON>, …]}`.
  - `GET /api/status`: `{"apiVersion":1,"round":3,"phase":"PLANNING","currentPlayer":"raynor"|null}`.
  - `GET /api/meta`: `{"apiVersion":1,"gameId":"<uuid>","players":[…],"ruleset":{"broodWar":false,"variants":[]}}`
    — never any token.
  - `GET /api/catalog`: `CatalogExporter.toJson` verbatim (`schemaVersion:16`).
  - `GET /api/health`: `{"apiVersion":1,"status":"ok"}`.
- **`ServerMain.start(int port, long seed) → Running(app, GameHost, Seats, players, gameId)`**;
  `port=0` binds an ephemeral port (`running.port()`), `running.stop()` stops Javalin + closes the
  host. `main` prints each seat's bearer token to stdout — the only way to obtain one until S6's
  `POST /admin/bootstrap`.
- **Auth header:** `Authorization: Bearer <token>`. Status-code split: `422` for rule refusals,
  `409` reserved for a future genuine state-conflict.
