# 4. HTTP API

> Packages: `scboardgame.server.http` (`CommandHandler`, `ReadHandlers`, `BearerAuth`,
> `HttpErrorHandling`, typed `UnauthorizedException`/`ForbiddenException`), `scboardgame.server.stream`
> (`SseChannel`, ch. 5), `scboardgame.server.bootstrap` (`AdminHandlers`, ch. 6). Framework: Javalin
> 7.2.2 on Jetty, wired in `ServerMain`.

All JSON in/out; the observe stream is SSE. Every viewpoint is taken from the seat token, never a
query parameter the caller can spoof. Every response envelope carries `"apiVersion": 1`.

## Framework note (Javalin 7)

Javalin 7 no longer implements the routing interface on the `Javalin` instance. Routes and exception
handlers are registered via `JavalinConfig.routes` (a `JavalinDefaultRoutingApi`) **inside**
`Javalin.create(config -> { config.routes.get(...); ... })`. Each handler class exposes a
`register(JavalinDefaultRoutingApi routes)` method that `ServerMain` calls from that block.

## Endpoint surface

### Control

| Method & path | Purpose | Success | Failure |
|---|---|---|---|
| `POST /api/commands` | Submit one command as your seat's player | `200` + your redacted events (each with its `seq`) | `400` malformed, `401` bad/missing token, `403` acting as another player, `422` + `Rejection` (with `RuleId`) on engine refusal |

### Observe & read

| Method & path | Purpose | Notes |
|---|---|---|
| `GET /api/events` | SSE stream of redacted event deltas for your seat | `id: <seq>`; resumable via `Last-Event-ID` (ch. 5) |
| `GET /api/view` | Bootstrap/reconnect `PlayerView` snapshot for your seat | Includes the `seq` watermark to resume the stream from (ch. 5) |
| `GET /api/legal-commands` | Commands your seat may legally issue now | Passthrough of `Engine.legalCommands`; one canonical payment per candidate (M4.5 caveat) |
| `GET /api/status` | Round, phase, whose turn | Derived from `flow.stack()`; public, safe for any seat |
| `GET /api/catalog` | The static catalog JSON | `CatalogExporter.toJson`; carries `schemaVersion`, cacheable |
| `GET /api/meta` | Game id, seats/players, ruleset, `apiVersion` | Non-secret — never exposes tokens |
| `GET /api/health` | Liveness/readiness | Trivial |

### Lifecycle / admin (ch. 6, 7)

| Method & path | Purpose |
|---|---|
| `POST /admin/bootstrap` | Provision the initial `GameState` (`{players, ruleset, seed}` → `newGame`, mint seats) |
| `POST /admin/snapshot` | Force a durable `GameState` snapshot |

Deliberately **absent:** any endpoint that creates/lists/destroys *other* games (a manager concern),
and any endpoint returning an un-redacted `GameState` to a normal seat.

## The `POST /api/commands` pipeline

`CommandHandler.handle` runs exactly this sequence (architecture §2.3):

1. **Resolve the bearer token** to a seat `PlayerId` (`BearerAuth.requireSeat`) → `401` if missing/invalid.
2. **Decode the body** via `CommandCodec.decode(ctx.body())` → `400` (a `DecodeError`) on any malformed/unknown/extra/missing/unparseable input.
3. **Impersonation guard:** the decoded command's own `player` component (`CommandActor.actorOf`, which reflects the `player` record component — `Command` has no interface-level `player()` accessor) must equal the seat → `403` otherwise.
4. **`GameHost.submit(seat, command)`** → `Accepted` maps to `200`, `Refused` to `422`.

The impersonation guard is orthogonal to engine legality: the token check guards *who you may act as*;
the engine independently checks *whether the move is legal*.

## Request / response shapes

**`POST /api/commands` request** — the bare `CommandCodec` shape:
```json
{ "@type": "PlaceOrder", "player": "player1", "type": "BUILD", "planet": "..." }
```

**`200`** — a flat envelope with one top-level `apiVersion` (the per-delivery `eventEnvelope` shape is
reserved for the SSE stream, where each delivery travels alone):
```json
{ "apiVersion": 1, "events": [ { "seq": 7, "event": { "@kind": "OrderPlaced", "...": "..." } } ] }
```

**`422`** — `OutboundJson.rejectionEnvelope`, carrying the governing `RuleId` (on a component named `rule`):
```json
{ "apiVersion": 1, "rejection": { "@kind": "NotYourTurn", "rule": "PLAN_BG_020", "...": "..." } }
```

**`400` / `401` / `403`** — a uniform error envelope:
```json
{ "apiVersion": 1, "error": "<message>" }
```

**`GET /api/legal-commands`:**
```json
{ "apiVersion": 1, "commands": [ { "@type": "PlaceOrder", "player": "player1", "...": "..." } ] }
```

**`GET /api/status`:**
```json
{ "apiVersion": 1, "round": 3, "phase": "PLANNING", "currentPlayer": "player1" }
```
(`currentPlayer` may be `null`.)

**`GET /api/meta`** (never any token):
```json
{ "apiVersion": 1, "gameId": "<uuid>", "players": ["player1", "player2"], "ruleset": { "broodWar": false, "variants": [] } }
```

**`GET /api/view`** — see [ch. 5](05-observe-and-reconnect.md):
```json
{ "apiVersion": 1, "seq": 42, "view": { "...redacted PlayerView..." } }
```

**`GET /api/catalog`** — the engine's `CatalogExporter.toJson` output verbatim, including
`"schemaVersion": 16`. **`GET /api/health`** — `{ "apiVersion": 1, "status": "ok" }`.

## Status-code policy

- `400` — malformed/unparseable request body (a codec `DecodeError`), never a `500`, never a partial command.
- `401` — missing or invalid bearer token.
- `403` — a well-formed command whose `player` isn't the token's seat (impersonation).
- `422` — a well-formed but rules-illegal command; body is the `Rejection` with its `RuleId`. `409` is
  reserved for a genuine future state-conflict (none exists today).

`HttpErrorHandling` registers the exception handlers mapping the typed `DecodeError` /
`UnauthorizedException` / `ForbiddenException` to `400`/`401`/`403`.

## Framework isolation

Only `http/`, `stream/`, `bootstrap/` handler classes, and `ServerMain` import Javalin. `host/` and
`codec/` are framework-agnostic — the framework is a reversible choice scoped to those packages.
