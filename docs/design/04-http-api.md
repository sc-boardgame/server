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
| `POST /api/commands` | Submit one command as your seat's player | `200` + your redacted events (each with its `seq`) | `400` malformed, `401` bad/missing token, `403` acting as another player, `422` + `Rejection` (with `RuleId`) on engine refusal, `503` + `Retry-After` on a transient durability failure, `409` when fenced by another writer (persistence P2 — see below) |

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
4. **`GameHost.submit(seat, command)`** → `Accepted` maps to `200`, `Refused` to `422`, `Unavailable`
   to `503` (transient) or `409` (fenced) — see below.

The impersonation guard is orthogonal to engine legality: the token check guards *who you may act as*;
the engine independently checks *whether the move is legal*.

## Durability failures — `503` and `409` (persistence P2)

`GameHost.submit` can return a third outcome besides `Accepted`/`Refused`: `Unavailable(reason,
fenced)` (ch. 2, ch. 6) — the command was legal and reduced, but the journal could not make it
durable, so **nothing was committed**. `CommandHandler.respondUnavailable` maps it:

- **`503` + `Retry-After: 2`** when `fenced = false` — a transient failure (e.g. a lost database
  connection). The identical command is safe to resend: `Journal.append` is required to be
  idempotent and definitive (ch. 6), so nothing partial was left behind.
- **`409`** when `fenced = true` — another container has taken over this game (ch. 6's epoch
  fencing). Retrying against *this* process can never succeed, so it must not look retryable; the
  client needs to be redirected to whoever now owns the game. On the first fenced result,
  `ServerMain` logs at ERROR and begins shutdown so an orchestrator restarts or reaps the container.

Both carry `{"apiVersion":1,"error":"<reason>","retryable":<bool>}`. **These must stay clearly
distinct from `422`**: an engine rule refusal is always `422`, regardless of what's backing the
journal — conflating a durability failure with a rules refusal would tell a client its legal move
was illegal, which is both false and unactionable. `409` was reserved through S6 for "a genuine
future state-conflict"; persistence P2 is that conflict.

**Verified at two levels, one gap named precisely.** The `409`/`503` mapping itself is exercised by
unit tests with a `Journal` test double and passes. `PostgresJournalFencingTest` now also runs
against real PostgreSQL 17 and confirms a real `PostgresJournal` throws `JournalFencedException`
when a second writer's epoch fences the first out — the journal-level behavior this HTTP mapping
relies on (ch. 6, ch. 10). What remains untested is the specific interleaving behind the Critical
F1 defect (a commit that lands durably while its acknowledgement is lost, racing a lease revocation)
producing exactly the right HTTP response under a genuine, uncontrolled network failure — F1's
regression tests reproduce that state directly rather than forcing the race itself, so treat that
narrow case as reasoned-and-tested-under-simulation, not observed occurring on its own (ch. 6).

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
`"schemaVersion": 31`. **`GET /api/health`** — `{ "apiVersion": 1, "status": "ok" }`.

> **`GET /api/legal-commands` payload size (engine M11).** `LegalCommandGenerator.
> legalPlayEventCards` crosses every held revealed card against every candidate
> `EventCardResolution`, and every 2-card pair against the cross product of both cards' candidates.
> `relocateUnitsChoices` alone enumerates every subset up to `maxUnits` of one area's units times
> every friendly-or-empty area in the galaxy; `gainUnitsChoices` enumerates every printed OR-branch
> times every friendly-or-empty area. With 12 planets of 2–4 areas each, a mid-game board plausibly
> yields **thousands** of `PlayEventCard` entries in one response — not a bug (the endpoint is a
> straight passthrough, ch. 1), but a real payload-size concern for a console that lists them
> individually.
>
> **Measured, Iteration 5 live verification** (`ui-browser/docs/agents/tasks/iteration5/
> live-verification.md` §3d): a real two-seat hotseat game driven over HTTP from Setup to
> `GAME_OVER` saw a largest single `GET /legal-commands` response of **40 entries / 6,260 bytes /
> 39 `PlayEventCard` entries**, at Regrouping Step 8. That is far below "thousands" — **but the game
> reached `GAME_OVER` during round 1**, before a board state that could be called "mid-game" ever
> formed (few planets settled, small hands), so this measurement rules out only "already thousands
> in round 1," which nobody predicted. **The mid/late-game concern above is neither confirmed nor
> refuted** by this run; a true mid/late-game measurement (many planets held, several units per
> area, several cards in hand) remains unmeasured. Treat both numbers as live — the "thousands"
> worry and the "40 in round 1" observation — until someone measures a genuinely developed board.
> If a future measurement confirms the concern, the fix is an engine/server conversation (a
> candidate cap, or a "resolutions are client-composed, like payments" carve-out — the same
> exception the five construction commands already get for `payment`), not something the console
> should paper over client-side.

## Status-code policy

- `400` — malformed/unparseable request body (a codec `DecodeError`), never a `500`, never a partial command.
- `401` — missing or invalid bearer token.
- `403` — a well-formed command whose `player` isn't the token's seat (impersonation).
- `422` — a well-formed but rules-illegal command; body is the `Rejection` with its `RuleId`. Never
  used for a durability failure.
- `503` — a transient persistence failure (`Unavailable(fenced = false)`); carries `Retry-After`. The
  identical command may be safely retried.
- `409` — this container has been fenced out by another writer for the same game
  (`Unavailable(fenced = true)`, persistence P2's epoch fencing, ch. 6). Non-retryable against this
  process.

`HttpErrorHandling` registers the exception handlers mapping the typed `DecodeError` /
`UnauthorizedException` / `ForbiddenException` to `400`/`401`/`403`.

## Framework isolation

Only `http/`, `stream/`, `bootstrap/` handler classes, and `ServerMain` import Javalin. `host/` and
`codec/` are framework-agnostic — the framework is a reversible choice scoped to those packages.
