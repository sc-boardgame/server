# 7. Identity & authorization

> Package: `scboardgame.server.auth` (`Seats`, `InMemorySeats`, `CommandActor`),
> `scboardgame.server.http` (`BearerAuth`), and the admin gate in `scboardgame.server.bootstrap`
> (`AdminHandlers`).

The engine has no notion of *who* is allowed to act as a leader — `PlayerId` is just a leader name.
The server adds the thinnest possible layer, and nothing more.

## Seats and tokens

At provisioning, the set of `PlayerId`s is known, and one opaque **bearer token** is minted per seat
(`InMemorySeats.mint(...)` — 256 bits of `SecureRandom`, URL-safe base64). A token binds a connection
to exactly one `PlayerId`.

```
Seats.resolve(String token) -> Optional<PlayerId>
Seats.tokensByPlayer() -> Map<PlayerId, String>   // for startup printout / meta; never exposed on /api/meta
```

`Seats` is an interface so a future manager can swap in signed/short-lived tokens without touching any
handler. Tokens travel as `Authorization: Bearer <token>`; `BearerAuth.requireSeat(ctx, seats)`
resolves them or throws `UnauthorizedException` (→ HTTP 401).

## The one authorization rule that matters

**You may only issue commands as yourself.** On `POST /api/commands`, the handler resolves the token to
a `PlayerId` and asserts the decoded command's own `player` equals it (→ 403 otherwise). Because
`Command` has no interface-level `player()` accessor, `CommandActor.actorOf(Command)` extracts it by
reflecting the record's `player` component (present on every command variant).

This impersonation guard is **orthogonal to rule legality**: the token check guards *who you may act
as*; the engine independently checks *whether the move is legal* (returning a `Rejection` if not). The
two are separate concerns and both apply.

## Authorization on observe

A seat token also selects the **redaction viewpoint** for the event stream (`GET /api/events`) and the
bootstrap snapshot (`GET /api/view`): you observe the game *as your player*, seeing your own hidden
info and nobody else's. The viewpoint is always the token's player, never a query parameter the caller
could spoof.

## The admin token (provisioning/ops)

`POST /admin/bootstrap` and `POST /admin/snapshot` are gated by a **distinct admin token**, sent as an
`X-Admin-Token` header (not a seat bearer token). It is checked with a constant-time comparison; a
miss maps to HTTP 401.

**Source of the token (P3):** `ServerMain.resolveAdminToken(String envToken)` reads `SCBG_ADMIN_TOKEN`
from the environment first — used **verbatim** if set and non-blank, so a manager or
`docker-compose.yml` can configure a fixed token without scraping stdout. A blank-but-present value is
treated as absent (never used as the literal token), so a misconfigured empty variable can't silently
weaken the gate to "no real token required." Only when `SCBG_ADMIN_TOKEN` is unset does `ServerMain`
fall back to minting a fresh 256-bit `SecureRandom` token, exactly as before P3, and print it to
stdout alongside the seat tokens — still the only issuance path when no environment override is
supplied.

## Seat tokens change across a container restart — read this before filing a bug (P3)

**Every seat's bearer token is minted fresh in every container** (`InMemorySeats.mint`, called from
`ServerMain`'s shared wiring on every start, in every persistence mode). Under the containerized
deployment model (ch. 1, ch. 6), where restart is the *ordinary* way a game continues, this has a
concrete operational consequence: a container that dies and is replaced with the same
`SCBG_GAME_ID` rebuilds an **identical** `GameState` and resumes the `seq` counter correctly — but it
hands out **different seat tokens**. A client still holding the previous container's token gets a
plain `401` from the replacement and must obtain a new one out of band; there is no signal from the
old token that distinguishes "wrong token" from "your token belonged to a container that no longer
exists." This is verified twice over: `ResumeAcrossRestartTest` asserts it and now runs against real
PostgreSQL 17 and passes (ch. 6), and a real `docker compose restart server` with `SCBG_GAME_ID`
pinned independently confirmed new seat tokens being minted on restart during P3's container
verification (ch. 9) — observed happening in practice, not just in a unit test, and confirmed to be
this same deliberate behavior rather than a new defect.

This is a deliberate consequence of tokens being in-process state rather than derived data, not a
resume defect: `Seats` is an interface (below) precisely so a manager can later supply stable,
signed tokens that survive a restart, with no change needed on the persistence side.

## The spectator problem (open)

The engine's redaction is strictly per-`PlayerId`: both `viewFor` and `EventRedactor.redact` *require*
a real player viewpoint. There is no "public only" viewpoint for a pure spectator (a caster, an
observer, a replay viewer). The server ships **player-only** and does **not** build the fragile interim
"redact for one player then strip their own private info" projection — that re-implements a redaction
judgment the engine owns. The API is shaped so a viewpoint is always an explicit parameter (a seat
token today); a real spectator viewpoint needs a small, well-scoped engine addition (a public/spectator
redaction that reveals only what *every* player can see), pursued separately.

## Trust model

For this first version, the server assumes it sits **behind a trusted manager / gateway** (not exposed
raw to the internet): seat tokens are bearer tokens over TLS, issued by the provisioning step, with no
user accounts of their own. Real authentication/identity is a manager/gateway concern. The token checks
are kept pluggable (`Seats` interface, the admin-gate check) so the manager can later supply
signed/short-lived tokens without changing handler code.

## Bug reports (ch. 4)

`POST /api/bug-report` needs a seat token. The issue holds every seat's hidden information only if
the game is over or the repository is private (ch. 4).

**The GitHub PAT is a second credential this server holds**, alongside the seat and admin tokens, and
it is the one with reach outside the process. It lives only in `BugReportConfig.Destination`, is read
only by `HttpGitHubIssues`, and is written only into an outbound `Authorization` header — never a
response, an issue body, an error message or a log line. `Redaction` scrubs it from upstream error
text (the one string the server does not author) and from the assembled issue; `Destination.toString`
redacts like `PersistenceConfig`'s password. Scope the PAT to the single repository that should
receive reports: anyone who can reach the server can cause an issue to be created with it.

## Known limits

- Tokens the server minted are printed at startup, injected ones are not. A seat gets a new token with
  `PUT /admin/seats/{player}/token`; the manager does that when a seat changes hands.
- After a `/admin/bootstrap` hot-replace, the seat tokens change (new game, new seats), but the
  observe endpoints (`/api/view`, SSE) are not yet registry-aware (ch. 2) — a documented follow-up.
- **Seat tokens also change across an ordinary container restart** (P3, see above) — a distinct
  gotcha from the bootstrap one, and the more operationally significant one under the containerized
  deployment model (ch. 6), where restart is expected to happen routinely rather than as an admin
  action.
- The admin token now has an environment-variable override (`SCBG_ADMIN_TOKEN`); it still has no
  rotation or revocation of its own beyond restarting the container with a new value.
- The bug-report PAT (`SC_BUGREPORT_GITHUB_TOKEN`) has no rotation either.
