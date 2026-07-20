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
`X-Admin-Token` header (not a seat bearer token). It is a separate 256-bit `SecureRandom` secret,
checked with a constant-time comparison; a miss maps to HTTP 401. `ServerMain` mints it at startup and
prints it to stdout alongside the seat tokens — today's only issuance path, since there is no
token-issuance endpoint in this version.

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

## Known limits

- Tokens are in-memory and printed at startup; there is no rotation or revocation. A manager layer owns
  that.
- After a `/admin/bootstrap` hot-replace, the seat tokens change (new game, new seats), but the
  observe endpoints (`/api/view`, SSE) are not yet registry-aware (ch. 2) — a documented follow-up.
