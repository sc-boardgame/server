# Single-Game Server — Network API Reference

> **Audience:** UI / client developers building against the running server (the thing you actually
> talk to over the network). This documents the exact wire API: every HTTP endpoint, the SSE event
> stream and its reconnect scheme, the JSON encoding of engine types, and auth.
>
> The **data** you send and receive (commands, events, the view, the catalog) is defined by the
> engine. For the field-by-field shape of every command, event, state record, and catalog type, read
> the companion [**engine API reference**](../../rulesEngine/docs/api-reference.md). This document
> covers only the *transport* around those types.
>
> **Framework:** Javalin 7.2 on Jetty. **Default port:** `7070` (override with `args[0]` /
> `./gradlew run --args="8080"`). All bodies are JSON; the observe stream is SSE. Every JSON response
> carries `"apiVersion": 1`.
>
> This is a **one-game-per-process** server: it owns one authoritative `GameState`, threads commands
> through `Engine.reduce`, and streams per-seat redacted events. Multi-game/matchmaking is out of
> scope (a future manager layer). See the [README](../README.md) and
> [design docs](design/README.md) for the why.

---

## 1. At a glance

```
  ┌─────────┐   POST /api/commands (Bearer)        ┌──────────────────────┐
  │         │ ───────────────────────────────────▶ │                      │
  │  UI /   │   GET  /api/view    (bootstrap)       │   Single-game        │
  │ client  │ ◀─────────────────────────────────── │   server             │
  │         │   GET  /api/events  (SSE deltas)      │   (wraps rulesEngine)│
  │         │   GET  /api/legal-commands            │                      │
  └─────────┘   GET  /api/catalog / status / meta   └──────────────────────┘
       ▲  authenticate every call with:  Authorization: Bearer <seatToken>
       └─ bootstrap once from /api/view, then live on the /api/events feed.
```

**Typical client lifecycle:**
1. Obtain your **seat token** (see [§5 Auth](#5-auth--sessions)).
2. `GET /api/catalog` once → static reference data (names, costs, icons, limits). Cache it.
3. `GET /api/view` → a redacted `PlayerView` snapshot **and** a resume watermark `seq`. Render the board.
4. Open `GET /api/events` (SSE) with `Last-Event-ID: <that seq>` → live redacted event deltas; patch your model.
5. `GET /api/legal-commands` whenever you need to know what buttons to enable.
6. `POST /api/commands` to act. The `200` response returns your own redacted events; the same events also arrive on the SSE feed.

---

## 2. Endpoints

Auth column: **Bearer** = `Authorization: Bearer <seatToken>` (identifies your seat); **Admin** =
`X-Admin-Token: <adminToken>`; **public** = none.

### Control

| Method & path | Auth | Request body | Success (`200`) | Errors |
|---|---|---|---|---|
| `POST /api/commands` | Bearer | one command: `{"@type":"<Variant>","player":"<leader>",...}` | `{"apiVersion":1,"events":[{"seq":<long>,"event":<RedactedEvent>},...]}` — **your own redacted** events | `400` malformed/undecodable; `401` bad/missing token; `403` command's `player` ≠ your seat; `422` `{"apiVersion":1,"rejection":{...}}` on rule refusal |

The `events[]` entries are stamped with their global `seq` (command-log order). Note this `200` shape
is *flat* (`apiVersion` at top level); the SSE frame nests `apiVersion`/`seq`/`event` per delivery.
`409` is reserved for a future state-conflict and is not emitted today.

### Observe & read

| Method & path | Auth | Purpose | Success body |
|---|---|---|---|
| `GET /api/events` | Bearer | SSE stream of redacted event deltas for your seat | `text/event-stream`; frames `id: <seq>\ndata: <envelope>\n\n`. Resumable via `Last-Event-ID`. See [§3](#3-the-sse-event-stream). |
| `GET /api/view` | Bearer | Bootstrap/reconnect snapshot + resume watermark | `{"apiVersion":1,"seq":<watermark>,"view":<redacted PlayerView>}` |
| `GET /api/legal-commands` | Bearer | Commands your seat may legally issue now | `{"apiVersion":1,"commands":[<ready-to-POST command>,...]}` |
| `GET /api/status` | public | Round / phase / whose turn | `{"apiVersion":1,"round":<int>,"phase":"<enum>","currentPlayer":<leader\|null>}` |
| `GET /api/catalog` | public | Static rules catalog JSON | `CatalogExporter.toJson` verbatim (carries `"schemaVersion"`; cacheable) |
| `GET /api/meta` | public | Game id, seats, ruleset (never a token) | `{"apiVersion":1,"gameId":"<uuid>","players":["<leader>",...],"ruleset":{"broodWar":<bool>,"variants":[...]}}` |
| `GET /api/health` | public | Liveness | `{"apiVersion":1,"status":"ok"}` |

- `phase` ∈ `{SETUP, PLANNING, EXECUTION, REGROUPING, GAME_OVER}`; `currentPlayer` is a leader string or `null`.
- `GET /api/legal-commands` is a passthrough of `Engine.legalCommands` — each element is a fully-formed,
  ready-to-POST command object (offers one canonical payment per build/purchase candidate, not the
  whole payment space).
- `GET /api/view`'s `seq` is read **atomically** with the view, so it is the exact point to resume the
  SSE feed from.

### Lifecycle / admin

| Method & path | Auth | Request body | Success (`200`) |
|---|---|---|---|
| `POST /admin/bootstrap` | Admin | see below | `{"apiVersion":1,"gameId":"<uuid>","players":[...],"seats":[{"player":"<leader>","token":"<seatToken>"},...]}` |
| `POST /admin/snapshot` | Admin | `{"file":"<path>"}` | `{"apiVersion":1,"watermark":<long>,"file":"<path>"}` |

`POST /admin/bootstrap` provisions (or replaces) the game and **returns fresh seat tokens**. Three modes:
- **Fresh:** `{"players":["raynor","kerrigan"],"ruleset":{"broodWar":false,"variants":[]},"seed":4242}`
- **Fresh + durable:** add `"journalFile":"<path>"`.
- **Resume:** `{"resumeJournalFile":"<path>"[,"resumeSnapshotFile":"<path>"]}` (players/ruleset/seed come from the journal header).

A bad body → `400`; a missing/invalid `X-Admin-Token` → `401` `{"apiVersion":1,"error":"missing or invalid X-Admin-Token"}`.

> **Known limitation (documented):** after a `POST /admin/bootstrap` hot-replace, `POST /api/commands`
> and the read endpoints follow the new game immediately, but `GET /api/view` and `GET /api/events`
> keep observing the *startup* game until the process restarts. The normal "provision once, then play"
> flow avoids this. Also: the running server currently serves `CatalogFixtures.m1Stub()` at
> `/api/catalog` — the exporter shape/`schemaVersion` are real, the content is the M1 stub fixture.

---

## 3. The SSE event stream (`GET /api/events`)

The steady-state channel. Each committed engine event becomes one SSE message, **redacted for your
seat before it reaches the stream**.

### Frame format

```
id: <seq>
data: {"apiVersion":1,"seq":<seq>,"event":{"@kind":"<Variant>", ...fields}}

```

- **`id:` is the global `seq`** — a monotonic `long` in command-log order. This is exactly what the
  browser `EventSource` echoes back as `Last-Event-ID` on reconnect.
- **`data:` is a self-describing envelope** `{apiVersion, seq, event}`; you can process a delivery from
  the `data:` line alone. The event's variant is tagged inside via `@kind` ([§4](#4-json-encoding-of-engine-types)).
- Normal deliveries use the default SSE event type (`message`) — no custom `event:` name.

Two seats legitimately receive **different projections of the same `seq`** (e.g. `StartingHandDrawn`
carries the full hand for its owner, empty for everyone else). Redaction uses the same
`EventRedactor` rules as `GET /api/view`, so the snapshot and the live feed never disagree.

### Reconnect / resume — `Last-Event-ID`

Send `Last-Event-ID: <lastSeen>` (a `long`) on reconnect. The server **subscribes first, then
backfills**:
1. Registers your live subscriber (so nothing from now on is missed).
2. Reads the current watermark `W`.
3. If `W - lastSeen > retentionWindow` (default `10_000`) → sends the too-far-behind control frame (below) and closes.
4. Otherwise backfills `(lastSeen, W]` by re-redacting raw journal events for your seat.
5. Drains live, skipping any delivery with `seq <= W` (boundary de-dup).

Absent `Last-Event-ID` ⇒ plain live drain from now, no replay.

On **backpressure/overflow** the server closes the connection rather than forwarding past a skipped
`seq` — reconnect and catch up via `Last-Event-ID`. Resume is gap-free and duplicate-free by
construction.

### Too-far-behind control frame

If you are past the retention window, instead of a normal delivery the server sends a distinct event
type and closes:

```
event: bootstrap-required
data: {"apiVersion":1,"watermark":<seq>}

```

**Client contract:** re-fetch `GET /api/view`, then reconnect using **that view response's own `seq`**
as the next `Last-Event-ID` (not the control frame's `watermark`, which is only a lower bound). The
journal is re-foldable truth, so the retention window is a tuning knob, never a correctness boundary.

---

## 4. JSON encoding of engine types

The engine ships typed Java values with **no wire format**; the server owns the JSON boundary
(package `scboardgame.server.codec`). Two halves:

- **Outbound (engine → JSON)** — fully generic (`OutboundJson`): one reflection pass over record
  components / sealed subtypes / enums / `Optional` / collections / ids. Covers every `RedactedEvent`,
  `PlayerView`, and `Rejection` with no per-variant code.
- **Inbound (JSON → `Command`)** — a strict hand-kept registry (`CommandCodec`); a build test fails
  if the engine adds a command the registry misses.

### Discriminators — how a sealed variant is tagged

`@`-prefixed keys (collision-proof, because real records have components literally named `type` and `kind`):

- **Inbound commands** use **`@type`** = the variant's Java simple name.
- **Everything else** — outbound events, rejections, and nested sealed unions (`Upgrade`,
  `ResourceCardId`) — use **`@kind`** = the variant's simple name.

The 48 valid inbound `@type` values are exactly the `Command` variant names from the
[engine reference §3](../../rulesEngine/docs/api-reference.md#3-commands-client--engine-input):
`ChooseFaction`, `PlacePlanet`, `PlaceBase`, `DeclineBasePlacement`, `PlaceZAxisRoute`,
`PlaceStartingForces`, `PlaceOrder`, `RevealOrder`, `ExecuteOrder`, `TakeEventCardOption`,
`PassBuildStep`, `BuildWorkers`, `BuildTransport`, `BuildUnit`, `BuildBase`,
`PurchaseBuildingOrModule`, `MoveUnit`, `TransportUnit`, `LiftBase`, `PassMobilizeStep`,
`DestroyUnit`, `DestroyBase`, `DestroyTransport`, `PlayEventCard`, `DeclineEventCards`,
`DiscardCombatCards`, `PairSkirmish`, `UnpairSkirmish`, `ConfirmArrangement`, `AssignSupport`,
`UnassignSupport`, `ConfirmSupport`, `PlaceStandardCard`, `PlaceReinforcementCard`,
`PlaceCombatCardFromDeck`, `UnplaceCombatCard`, `ConfirmCardPlacement`, `ResolveSkirmish`,
`ChooseSkirmishTarget`, `Retreat`, `UseStartOfBattleAbility`, `UseConsume`,
`PassStartOfBattleAbilities`, `ChooseEndOfDestroyUnitsCasualty`, `WithdrawCloakedUnit`,
`DeclineCloakWithdrawal`, `UseRecall`, `ChooseSplashCasualty` (the last eight are engine M9's
combat-ability commands: Step 2 start-of-battle abilities, Cloaking's withdraw-or-decline choice,
Recall, and the Step 7/8 forced-casualty choices — see
[engine reference §3.6](../../rulesEngine/docs/api-reference.md#36-combat--while-a-battleframe-is-open-btl-bg-cbt-bg-gvf-bg-key-bg)).

> Engine M10.1 added a trailing `destroys` field (`Set<UnitId>`, a tech-required unit's build-time
> destroy cost) to `BuildUnit` — `{"@type":"BuildUnit","player":...,"order":...,"unit":...,
> "areaIndex":...,"payment":[...],"destroys":[...]}` — encoded/decoded generically like any other
> `Set` (§4 value encoding rules below); no new command variant, so the count above stays 48.

### Value encoding rules

| Java shape | JSON |
|---|---|
| record | object, one key per component (declaration order); + `@type`/`@kind` if sealed |
| single-scalar record, **not** sealed (an id) | **bare scalar** — `PlayerId("raynor")`→`"raynor"`, `CardId(47)`→`47` |
| composite id (`OrderId`, `UnitId`, `RouteEndpoint`, `ModuleDefId`, …) | object |
| sealed id (`ResourceCardId`) | object with `@kind` |
| enum | `name()` string (`"BUILD"`, `"TERRAN"`, `"PLAN_BG_020"`) |
| `Optional` | its value, or JSON `null` when empty (never omitted) |
| `List` / `Set` | array |
| `Map` | array of `{"key":…,"value":…}` entries (composite keys can't be JSON keys) |

Inbound decoding is **strict**: malformed JSON, missing/blank/unknown `@type`, a missing field, an
**extra** field, a wrong scalar type, or an unparseable id all throw → HTTP `400` (never a partial
command). An `Optional` component may be absent/null. Well-formedness only — legality is the engine's
job (a well-formed-but-illegal command becomes a `Rejection` / `422`).

> **Note:** this outbound codec's `@kind`/`@type` tagging differs from the engine's own
> `CatalogExporter`, which uses a plain `"kind"` key and is used *only* for `GET /api/catalog`. Events,
> views, rejections, and commands use `@kind`/`@type`.

### Examples

**Submit a command** (`type` field coexists with the `@type` discriminator — exactly the collision the `@` prefix protects):
```json
{ "@type": "PlaceOrder", "player": "player1", "type": "BUILD", "planet": "char" }
```
Single-field: `{"@type":"DeclineEventCards","player":"player1"}`.

**Nested sealed union** (`PurchaseBuildingOrModule` with an `Upgrade`; payment `Map` as entries):
```json
{ "@type": "PurchaseBuildingOrModule",
  "player": "player1",
  "order": { "owner": "player1", "type": "MOBILIZE", "special": false, "index": 0 },
  "upgrade": { "@kind": "Building", "id": "terran_barracks" },
  "payment": [ { "key": { "@kind": "AreaResourceCardId", "planet": "char", "areaIndex": 0 }, "value": 1 } ] }
```

**Streamed event** (`GET /api/events`):
```
id: 7
data: {"apiVersion":1,"seq":7,"event":{"@kind":"OrderPlaced","owner":"player1","planet":"char"}}
```

**Rejection** (`422`):
```json
{ "apiVersion": 1, "rejection": { "@kind": "NotYourTurn", "expected": "player2", "actual": "player1", "rule": "PLAN_BG_020" } }
```

Every rejection carries a `rule` component (a `RuleId` enum `name()`); see the
[engine reference §4](../../rulesEngine/docs/api-reference.md#4-rejections-why-a-command-was-refused).
The `Rejection` surface is 96 variants as of engine M10.1 (up from 94 at engine M9), the two new
ones being `BuildingLevelSkipped` (`{"track":...,"currentLevel":...,"attemptedLevel":...,"rule":...}`)
and `InvalidTechRequiredUnitDestroyCost` (`{"requiredType":...,"requiredCount":...,"rule":...}`), both
tied to `BuildUnit`'s new `destroys` field above — encoded/decoded with no new codec code, same as
every other `Rejection`.

### Redaction boundary

`OutboundJson` is only ever handed a `RedactedEvent`, `PlayerView`, `Rejection`, or the catalog —
each already blanks/omits hidden info and the `Rng` by construction. No code path ever serializes a
raw `Event` or raw `GameState` to a seat.

---

## 5. Auth & sessions

- **Seat tokens.** One opaque bearer token per `PlayerId` (256-bit `SecureRandom`, URL-safe base64).
  A token binds a connection to exactly one seat. There are no cookies or server-side sessions — auth
  is pure bearer-per-request.
- **Identifying your seat.** Send `Authorization: Bearer <seatToken>` on every non-public call. The
  seat/viewpoint is **always** the token — never a query param or body field. An unresolved/missing/
  malformed token → HTTP `401`.
- **Where tokens come from.** Printed to stdout once at startup (one line per seat + the admin token),
  and returned by `POST /admin/bootstrap` in its `seats[]`. `GET /api/meta` never exposes a token.
- **Impersonation guard.** On `POST /api/commands`, the decoded command's own `player` component must
  equal your token's seat, else HTTP `403`. This is orthogonal to engine legality (which independently
  returns `422` for an illegal-but-well-formed move).
- **Admin token.** `POST /admin/*` are gated by a **separate** 256-bit secret sent as `X-Admin-Token`
  (constant-time compared), not `Authorization`.
- **No spectator viewpoint.** Engine redaction is strictly per-`PlayerId`; every observe path requires
  a seat token. Trust model: the server assumes it sits behind a trusted manager/gateway over TLS.

---

## 6. Persistence & resume (what a client must know)

- The **journal is the source of truth**, seeded from just `{players, ruleset, seed}` plus the command
  log — not a serialized state. A restart re-folds identical state (Setup shuffles included) and
  resumes the `seq` counter.
- **Global `seq` = command-log order**, the stable total order every `id:` / watermark refers to.
- **Resume is gap-free and dup-free by construction.** `GET /api/view` reads `(view, watermark)`
  atomically, so its `seq` is exactly where to resume the SSE feed. Backfill re-redacts from the
  journal, so a slow/dropped consumer never loses an event — worst case it is told to re-bootstrap
  from `/api/view`.
- Snapshots (`POST /admin/snapshot`) are a pure cache — they can save fold work, never change the
  result. A `DurableJournal` `fsync`s each append; the default in-memory journal is not durable across
  a process restart.

---

## 7. See also

- [**Engine API reference**](../../rulesEngine/docs/api-reference.md) — the exact shape of every
  command, event, state record, and catalog type carried over this API.
- [`quickstart.md`](quickstart.md) — drive a full game over `curl` in a few minutes.
- [`architecture.md`](architecture.md) and [`design/`](design/README.md) — the as-built design
  (concurrency, serialization, streaming, persistence, auth, engine coupling).
