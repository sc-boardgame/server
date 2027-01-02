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
`409` `{"error":...,"retryable":false}` means that no command will be taken from this seat any more: the
game's time is up, the other players voted the seat out, or another server has taken over the game.

### Observe & read

| Method & path | Auth | Purpose | Success body |
|---|---|---|---|
| `GET /api/events` | Bearer | SSE stream of redacted event deltas for your seat | `text/event-stream`; frames `id: <seq>\ndata: <envelope>\n\n`. Resumable via `Last-Event-ID`. See [§3](#3-the-sse-event-stream). |
| `GET /api/view` | Bearer | Bootstrap/reconnect snapshot + resume watermark | `{"apiVersion":1,"seq":<watermark>,"view":<redacted PlayerView>}` |
| `GET /api/legal-commands` | Bearer | Commands your seat may legally issue now | `{"apiVersion":1,"commands":[<ready-to-POST command>,...]}` |
| `GET /api/status` | public | Round / phase / whose turn | `{"apiVersion":1,"round":<int>,"phase":"<enum>","timeUp":<bool>,"ai":["<leader>",...],"aiWanted":["<leader>",...],"forfeited":["<leader>",...],"currentPlayer":<leader\|null>}`; see [Clocks](#clocks) |
| `GET /api/catalog` | public | Static rules catalog JSON | `CatalogExporter.toJson` verbatim (carries `"schemaVersion"`; cacheable) |
| `GET /api/meta` | public | Game id, seats, ruleset (never a token) | `{"apiVersion":1,"gameId":"<uuid>","players":["<leader>",...],"ruleset":{"broodWar":<bool>,"variants":[...]}}` |
| `GET /api/health` | public | Liveness | `{"apiVersion":1,"status":"ok"}` |
| `GET /api/bug-report/config` | public | Whether bug reporting is configured, and the client's size budget | `{"apiVersion":1,"enabled":<bool>,"maxTextChars":8000,"maxRequestBytes":131072}` |

- `phase` ∈ `{SETUP, PLANNING, EXECUTION, REGROUPING, GAME_OVER}`; `currentPlayer` is a leader string or `null`.
- In the scenario Trump Card, the Jim Raynor seat now and then decides for the Overmind nobody plays.
  `GET /api/view` then answers with the Overmind as `view.player`, `GET /api/legal-commands` with his
  commands, and `POST /api/commands` accepts them from that seat. `currentPlayer` names the seat.
- `GET /api/legal-commands` is a passthrough of `Engine.legalCommands` — each element is a fully-formed,
  ready-to-POST command object (offers one canonical payment per build/purchase candidate, not the
  whole payment space).
  > **Payload-size caveat (engine M11, `PlayEventCard`).** `LegalCommandGenerator.
  > legalPlayEventCards` crosses every held revealed card against every candidate
  > `EventCardResolution`, and every 2-card pair against the cross product of both cards' own
  > candidates. `relocateUnitsChoices` alone enumerates every subset up to `maxUnits` of one source
  > area's units times every friendly-or-empty area in the galaxy; `gainUnitsChoices` enumerates
  > every printed OR-branch times every friendly-or-empty area. With 12 planets of 2–4 areas each, a
  > mid-game board plausibly yields **thousands** of `PlayEventCard` entries in a single response.
  > This is mechanically fine for the codec (it's the same generic outbound encoder as everything
  > else) but is a real UI/payload-size concern for a console that lists every entry — see
  > [design ch. 4](design/04-http-api.md) and [ch. 3 §PCollections-typed fields](design/03-serialization-codec.md)
  > for the encoding, and doc 03 §7 of the console iteration-5 plan for the client-side mitigation. If
  > it proves too large in practice, the fix is an engine/server carve-out (a candidate cap, or
  > treating resolutions as client-composed like the five construction commands' `payment` already
  > is), not something a console should paper over.
- `GET /api/view`'s `seq` is read **atomically** with the view, so it is the exact point to resume the
  SSE feed from.

### Lifecycle / admin

| Method & path | Auth | Request body | Success (`200`) |
|---|---|---|---|
| `POST /admin/bootstrap` | Admin | see below | `{"apiVersion":1,"gameId":"<uuid>","players":[...],"seats":[{"player":"<leader>","token":"<seatToken>"},...]}` |
| `POST /admin/snapshot` | Admin | `{"file":"<path>"}` | `{"apiVersion":1,"watermark":<long>,"file":"<path>"}` |
| `PUT /admin/seats/{player}/token` | Admin | `{"token":"<32 to 512 characters of URL-safe base64>","ai":<bool>}`; `ai` is optional | `204`, no body |
| `GET /admin/replay` | Admin | — | `{"apiVersion":1,"format":1,"players":[...],"steps":<n>,"rounds":<n>,"winners":[...],"whole":<bool>}` |
| `GET /admin/replay/{player}` | Admin | — | `{"apiVersion":1,"format":1,"player":"<player>","start":<PlayerView>,"steps":[{"seq","actor","events":[...],"delta"},...]}` |

`PUT /admin/seats/{player}/token` is for a seat that somebody else takes over: the old token stops
working at once and the seat's open event streams are closed. `ai` says whether an AI plays the seat
from now on, `false` if left out; with the option `AI_FACTIONS_LAST` the seat chooses its faction later or
sooner because of it. It answers `400` for an unknown seat, or a token that is malformed
or another seat's. The caller must also change it where `SCBG_SEAT_TOKENS` comes from, or a restart
brings the old token back.

`GET /admin/replay/{player}` is the whole game so far as that seat saw it: its view before the first
command, then per command the redacted events and how the view changed. A `delta` is `null`
(unchanged), `[0, value]` (replaced), `[1, {field: delta}, [removed fields]?]` (object) or
`[2, length, {index: delta}]` (array, cut or grown to `length`). `whole` is `false` when a stored
game's later commands no longer fit today's rules; the recording then ends before the first of them.

`POST /admin/bootstrap` provisions (or replaces) the game and **returns fresh seat tokens**. Three modes:
- **Fresh:** `{"players":["raynor","kerrigan"],"ruleset":{"broodWar":false,"variants":[]},"seed":4242}`
- **Fresh + durable:** add `"journalFile":"<path>"`.
- **Resume:** `{"resumeJournalFile":"<path>"[,"resumeSnapshotFile":"<path>"]}` (players/ruleset/seed come from the journal header).

A bad body, or a ruleset the engine cannot play with that many seats → `400`; a missing/invalid `X-Admin-Token` → `401` `{"apiVersion":1,"error":"missing or invalid X-Admin-Token"}`.

### Clocks

A game can have a time limit (`SCBG_GAME_ENDS_AT`) and a turn timer (`SCBG_TURN_TIMER`).

| Method & path | Auth | Request body | Success (`200`) | Errors |
|---|---|---|---|---|
| `GET /api/clocks` | Bearer | – | `{"apiVersion":1,"clocks":<clocks>}` | `401` |
| `POST /api/clocks/back` | Bearer | – | as above. Says that the player is there, like any accepted command | `401` |
| `POST /api/clocks/vote` | Bearer | `{"choice":"AI"\|"REMOVE","key":"<provider>"}`; `key` is optional and names the provider whose saved API key the voter offers, never the key | as above | `400`; `401`; `409` no vote this seat may take part in |
| `POST /api/clocks/forfeit` | Bearer | – | as above. An AI asks its opponents whether it may give up | `401`; `409` not an AI, no human opponent, a teammate still in the game, or asked in this round already |
| `POST /api/clocks/forfeit/vote` | Bearer | `{"player":"<leader>","accept":<bool>}`: the AI, and whether it may give up | as above | `400`; `401`; `409` that seat doesn't ask this one |
| `GET /admin/seats` | Admin | – | `{"apiVersion":1,"aiWanted":[{"player":"<leader>","offer":{"from":"<leader>","provider":"..."}\|null},...],"waitingFor":[{"player":"<leader>","turn":<long\|null>},...],"idleSince":"<ISO time>"\|null}` | `401` |

```
{"gameLeftMs":<long|null>, "timeUp":<bool>,
 "turn":{"seconds":180,"maxExtensions":5,"everyTurns":3,"started":<bool>} | null,
 "seats":[{"player":"<leader>","by":"HUMAN|AI|AI_COMING|REMOVED|FORFEITED","leftMs":<long|null>,"limitMs":<long>,
           "extensions":<int>,"random":<bool>,"strikes":<int>},...],
 "vote":{"player":"<leader>","leftMs":<long>,"voters":[...],"voted":[...]} | null,
 "forfeitOffers":[{"player":"<leader>","voters":[...],"voted":[...]},...]}
```

- **Game timer.** When it ends, no command is taken any more, `phase` in `GET /api/status` is
  `GAME_OVER` and `timeUp` is true. Nobody wins.
- **Turn timer.** `leftMs` is null while a seat's clock stands still. It runs while the game waits for the
  seat and is full again with every new turn, order placement and battle step. The clocks start once
  every seat has opened its event stream, or 5 minutes after the first.
- **Extensions.** At zero one refills the clock by itself. `everyTurns` turns completed in time (an order
  placed or carried out) earn one more.
- **Random moves.** Without an extension the server makes random moves (`random`) until the game waits
  for somebody else. `strikes` counts such turns in a row without a sign of the player.
- **Vote.** After 3 strikes the other people vote for 2 minutes, and all clocks stand still. More than
  half of the votes for `REMOVE` make the seat forfeit (`REMOVED`). Otherwise, also without any vote, the
  seat is `AI_COMING` until the manager gives it to an AI, and listed in `aiWanted`. If nobody can vote,
  the game waits for the player.
- **AIs** have the same turn time and extensions as everybody. They are never voted on: out of time, they get
  random moves every time. The AI that takes over a seat after a vote has at least 5 minutes to arrive.
- **Forfeit offers.** An AI only gives up if more than half of its human opponents agree (`voters`); then the
  server makes it forfeit. It plays on once that can't happen any more, also after a tie, and if the round
  ends first. The game and its clocks go on meanwhile. Works in games without a timer too.
- **Turns.** `waitingFor` in `GET /admin/seats` lists the seats the game waits for, for the manager to notify.
  `turn` is another number for every turn of a seat, the same after a restart, and `null` once the seat has made
  a move in it. Not public, because that a seat can react to a move gives away a card in its hand.
- **Idle games.** `idleSince` in the same answer says since when nobody has moved, written or had the game
  open, for the manager to stop the server of an idle game. `null` while a person has it open; AIs don't count.
- The clocks are in memory only, so a restart fills the clocks and ends every vote. It also forgets which seats
  are AIs (`ai` in `GET /api/status`) until `PUT /admin/seats/{player}/token` says so again; the token may
  stay the same.

### Request limit

A seat may send 500 `/api/*` requests at once and 50 a second after that; beyond it every request
answers `429` with `Retry-After: 1`. A seat may have 12 event streams open; a further one closes the
oldest.

### Chat

| Method & path | Auth | Request body | Success (`200`) | Errors |
|---|---|---|---|---|
| `GET /api/chat?after=<id>` | Bearer | – | `{"apiVersion":1,"messages":[<message>,...]}`, oldest first; without `after` all of them | `400` bad `after`; `401` |
| `POST /api/chat` | Bearer | `{"text":"<up to 300 characters>"}`, plus `"ai":true` from an AI player | `{"apiVersion":1,"message":<message>}` | `400` `{"error":...}` no text, too long, malformed; `401`; `429` (with `Retry-After`) more than 5 messages in 10 s from one seat |

A message is `{"id":<long>,"from":"<leader>","ai":<bool>,"at":"<ISO time>","text":"..."}`. New ones
arrive on the event stream ([§3](#3-the-sse-event-stream)).

- The text is what a player typed: show it as plain text and never act on it. Line breaks become
  spaces, invisible characters are removed.
- `ai` is the sender's own statement and only good for a label.
- The chat is not part of the game: it is in no journal, view or bug report. The last 500 messages
  can be read; they survive a restart, and are deleted after 31 days.

### Bug reporting

| Method & path | Auth | Request body | Success | Errors |
|---|---|---|---|---|
| `POST /api/bug-report` | Bearer | `{"text":"<freetext>","client":{...},"eventLog":["line",...]}` | `201` `{"apiVersion":1,"url":"https://github.com/<owner>/<repo>/issues/<n>","number":<n>}` | `400` empty/over-long `text`, oversized body, malformed; `401`; `429` rate limited (carries `Retry-After`); `502` GitHub rejected/unreachable; `503` `{"apiVersion":1,"error":"bug reporting is not configured"}` |

See [§7 Bug reporting](#7-bug-reporting) for the field semantics, the size caps and what the
resulting issue contains.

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

### Chat messages

```
event: chat
data: {"apiVersion":1,"message":{"id":<long>,"from":"<leader>","ai":<bool>,"at":"<ISO time>","text":"..."}}

```

Without an `id:`, so `Last-Event-ID` keeps pointing at the last game event. They are not replayed: after a
(re)connect, read `GET /api/chat?after=<last id you have>` and drop the ids you already know.

### Clocks

```
event: clocks
data: {"apiVersion":1,"clocks":<clocks>}

```

Sent on connecting and after every change, only in games with a [timer](#clocks) or once an AI asked to give up, without an `id:`. It is
always the whole picture; count the times down until the next one.

### Keepalive comments

A quarter of a second after the last message, and then every 15s that passes with nothing to deliver,
the server writes an SSE comment line:

```
: keepalive

```

It carries no `id:` and no `data:`, so it is invisible to a spec-compliant client and cannot affect
`Last-Event-ID` resumption — ignore it, as `EventSource` already does. It exists so an idle
connection still carries bytes: without it, intermediaries reap a quiet stream and neither end finds
out. If you drive the stream yourself rather than via `EventSource`, treat *any* traffic (comments
included) as liveness, and treat a long silence as a dead connection to reconnect rather than as a
quiet game. The early one is for Safari on iPhones, which can hold back the end of an HTTP/2 stream
until more data comes.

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
  `ResourceCardId`, and — new at engine M11 — `EventCardResolution`) — use **`@kind`** = the
  variant's simple name.

**Two nested sealed unions as of engine M11:**
- **`EventCardResolution`** (16 permitted record variants; the 14th, engine `5124302`'s
  `ReceiveResourceTokensAndFreeTechnologyChoice {chosenTokenType: ResourceType | null, takeTechnology}`
  for the Brood War Event cards Encrypted Data Chip and Xel'Naga Artifact, and the 15th/16th, engine
  `6e614ce`'s `DefendOrderChoice` and `ExecuteLeadershipCardChoice` — see below) is carried on `PlayEventCard.resolutions`
  (`Map<EventCardId, EventCardResolution>`), keyed by the card it resolves; each entry's `value` is
  tagged `@kind` like any other nested union. It needs no special-case codec support — the same
  generic sealed-union machinery that already handles `Upgrade`/`ResourceCardId` covers it, including
  the zero-component `GainConquestPointChoice` (encodes as just `{"@kind":"GainConquestPointChoice"}`,
  no other keys).
- **`Command.PurchaseBuildingOrModule.Upgrade`** (`Building`|`Module`) now appears **two places**: as
  a direct command field (unchanged since before M11) and, new at M11.5, nested one level further
  inside `EventCardResolution.PurchaseBuildingOrModuleChoice.upgrade` — the same type, same `@kind`
  tagging, same codec, at two different nesting depths in the wire tree.

The 117 valid inbound `@type` values are exactly the `Command` variant names from the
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
`DeclineCloakWithdrawal`, `UseRecall`, `ChooseSplashCasualty` (these last eight are engine M9's
combat-ability commands: Step 2 start-of-battle abilities, Cloaking's withdraw-or-decline choice,
Recall, and the Step 7/8 forced-casualty choices — see
[engine reference §3.7 Combat](../../rulesEngine/docs/api-reference.md#37-combat--while-a-battleframe-is-open-btl-bg--cbt-bg--gvf-bg--key-bg-)
— **note the section number moved from §3.6 to §3.7 when M10.2 inserted a Research-order section
ahead of it**, so any older bookmark to §3.6 for combat is now stale),
`DrawResearchCombatCards`, `PassResearchStep`, `PurchaseTechnology`,
`ChooseSpecialResearchCapability` (engine M10.2/M10.4's research order and special orders — see
[engine reference §3.6 Research order](../../rulesEngine/docs/api-reference.md#36-research-order-rch-bg---while-a-researchframe-is-open)),
`UseEventCardStartOfBattleAbility`, `UseRetreatEventCard`, `UseAdaptiveStrategy`,
`ChooseAdaptiveStrategyCard` (engine M11.1/M11.2's own additions to Combat §3.7 above — a
battle-modifier Event-card ability and the Adaptive Strategy card-swap, both usable in place of the
ordinary Step 2/6 commands), `UseIndustrialStrategy`, `UseProgressiveStrategy`,
`UseSpecializedStrategy`, `DeclineStrategyChoice` (engine M11.2's Strategy-card family, resolved
before Regrouping Steps 1–7 run — see
[engine reference §3.8 Regrouping phase](../../rulesEngine/docs/api-reference.md#38-regrouping-phase--steps-8--9-regr-bg-);
`PlayEventCard`/`DeclineEventCards`/`DiscardCombatCards` above are the same §3.8's Step 8/9
commands — `PlayEventCard`'s variant name is unchanged but its shape grew, see below),
`UsePreemptiveAction`, `DeclinePreemptiveAction`, `UseUnexpectedAction`, `DeclineUnexpectedAction`,
`UseDoubleTime` (engine M11.6's three planning-time-triggered event cards — these do **not** route
through `PlayEventCard`; they are their own top-level commands, documented at
[engine reference §3.2 Planning phase](../../rulesEngine/docs/api-reference.md#32-planning-phase-plan-bg-)
and
[§3.3 Execution phase](../../rulesEngine/docs/api-reference.md#33-execution-phase--reveal--resolve-exec-bg-)).

> Engine M10.1 added a trailing `destroys` field (`Set<UnitId>`, a tech-required unit's build-time
> destroy cost) to `BuildUnit` — `{"@type":"BuildUnit","player":...,"order":...,"unit":...,
> "areaIndex":...,"payment":{...},"destroys":[...]}` — encoded/decoded generically like any other
> `Set` (§4 value encoding rules below); no new command variant.
>
> Engine M10.2–M10.4 added a trailing `special`/`useSpecialDiscount` boolean to `PlaceOrder`,
> `BuildWorkers`, `BuildTransport`, `BuildUnit`, `BuildBase`, and `PurchaseBuildingOrModule` (whether
> the command claims the special order's own discount/branch) — again a field change, not a new
> variant, encoded/decoded generically like any other `boolean`.

### Brood War (engine BW1–BW10, pin `70a79f8` → `0e05081`)

The engine's Brood War arc added **33** command variants (66 → 99), **56** event variants
(117 → 173), **61** rejection variants (130 → 191), and bumped the catalog schema **36 → 65**. The
codecs needed no new machinery: every new field type is an id record, an enum, a sealed union, an
`Optional`, or a pcollection — the four categories `IdCodec.decodeClass` already enumerates — so
the whole server-side cost was 33 `CommandCodec` registry lines and the drift-alarm numbers.

**The one breaking wire change: `payment`.** Engine `c4e7869` (BW2) wrapped the bare
`Map<ResourceCardId, Integer>` in `engine.command.Payment`, a record pairing the worker assignment
with a `Map<ResourceType, Integer>` of mineral/gas resource tokens to discard alongside it
(`RES-BW-105`). `Payment` is a plain record, not a sealed variant, so it carries **no** `@kind`:

```json
"payment": { "workers": [ { "key": …, "value": 1 } ], "tokens": [ { "key": "MINERAL", "value": 2 } ] }
```

This affects all seven purchase commands — `BuildWorkers`, `BuildTransport`, `BuildUnit`,
`BuildBase`, `PurchaseBuildingOrModule`, `PurchaseTechnology`, `UseStartOfBattleAbility`,
`UseIndustrialStrategy` — plus `EventCardResolution.PurchaseBuildingOrModuleChoice` /
`PurchaseTechnologyChoice`. A client still sending the bare array now gets a `400`. Under the base
ruleset `tokens` is always `[]`, but it is never omitted.

**Two existing commands grew fields**, both encoded generically and both defaulted by an engine
convenience constructor:

- `ExecuteOrder` → `starEffectiveType` (`OrderType | null`) and `starTreatAsSpecial` (`boolean`),
  meaningful only for Mengsk's Star order (`OrderType.STAR`, granted by the Stage I Leadership card
  *The Sons Of Korhal*) and refused as unexpected on any other order type.
- `TransportUnit` → `useOffensiveModule` (`boolean`), the Offensive module's Limited-Orbital-Defense
  override (`MOD-BW-140`).

**New nested unions on the inbound surface**, all `@kind`-tagged like `Upgrade`:
`LeadershipCardResolution` (carried by `ChooseLeadershipCard.resolution`, an `Optional` of a sealed
union — the first of its kind inbound), `HeroRetaliationTarget`
(`ChooseHeroRetaliationTarget.target`), and `CollateralDamageChoice`
(`ChooseCollateralDamageTarget.choice`, whose three branches are component-less and therefore
encode as `{"@kind":"DestroyBase"}` and friends, exactly like `GainConquestPointChoice`).

**New composite ids**: `LeadershipCardId {faction, stage, index}`, `GuardTokenId {owner, index}`,
`InstallationId {owner, type, index}` — all three have more than one component, so the scalar-unwrap
rule does not apply and they stay structured objects.

The 33 new `@type` values, by engine milestone:

| Milestone | Commands |
| --- | --- |
| BW3 Leadership framework | `ChooseLeadershipCard`, `BuildUnitOntoLeadershipCard`, `MoveUnitsFromLeadershipCard`, `UseConclaveFleetReaction`, `DeclineOrderRevealReaction`, `UseMaelstromReaction`, `ChooseRegroupingResourceTokens`, `UndepleteResourceCards` |
| BW4 Board installations | `PlaceInstallation`, `UseWarpGateRelocation`, `DeclineWarpGateRelocation` |
| BW6 Defend order & guard tokens | `UseDefendOrder`, `MoveUnitForDefend`, `TransportUnitForDefend`, `PassDefendMoveUnits`, `UseGuardToken` |
| BW7 New modules | `UseDefensiveModule` (Assist and Offensive are flags on existing commands, not variants) |
| BW8/BW9 New combat keywords | `ChooseCollateralDamageTarget`, `ChooseForcedDestroyTarget`, `ChooseStartOfBattleForcedDestroyTarget`, `UseRecharge`, `DeclineRecharge`, `UseInfestCommandCenterSwap`, `DeclineInfestCommandCenterSwap` |
| BW10 Heroes & Stage II Leadership | `PlaceHero`, `RespawnHero`, `DeclineHeroRespawn`, `ChooseHeroRetaliationTarget`, `DeclineHeroRetaliation`, `ResearchFreeHeroTechnology`, `DeclineFreeHeroTechnology`, `SearchCombatDeck`, `UseHeroStartOfBattleAbility` |

None of these is gated by the server: the ruleset is the engine's business, and a Brood War command
sent into a base-game game is refused by the engine with `Rejection.ComponentNotAvailableUnderRuleset`
(or the relevant "no such choice is pending" guard), a `422`, never a codec `400`.

### BW10.10–BW10.13 and the Stage III Leadership cards (pin `1af0191` → `5124302`)

The next engine move added **11** command variants (99 → 110), **28** event variants (173 → 201,
raw and redacted alike), **14** rejection variants (191 → 205), and bumped the catalog schema
**65 → 74** (one bump per engine commit, ending with rulesEngine #37's Brood War Event cards and #43's
Encrypted Data Chip/Xel'Naga Artifact effects). As
before, the codecs needed no new machinery: the server-side cost was 11 `CommandCodec` registry lines
plus the drift-alarm numbers.

| Engine milestone | New `@type` values |
| --- | --- |
| BW10.11 Make Do With Little | `BuildFreeWorker {player, order}`, `BuildFreeTransport {player, order, route}` |
| BW10.12 Tactical Mastery | `PlaceConquestPointToken {player, planet, areaIndex}` |
| BW10.13 Khala Devotee | `RotateOrderStack {player, planet}`, `DeclineOrderStackRotation {player}` |
| BW11 Terran Stage III | `PlaceFreeLeadershipUnit {player, unit, planet, areaIndex}`, `ChoosePsiDisruptorPlanet {player, planet}`, `RetreatFromPsiDisruptor {player, units[], route, destAreaIndex}` |
| BW11 Protoss Stage III | `UseReturnToAiur {player, destroyedFirst[], routes[]}`, `UseUltimateSacrifice {player, sacrificed, areaIndex}`, `DeclineBonusOrderPlacement {player}` |

**Inbound union growth:** `LeadershipCardResolution` (on `ChooseLeadershipCard.resolution`) gains
`DestroysTransports {transports[]}` and `ChoosesPlanet {planet}`, both `@kind`-tagged. `ChoosesPlanet`
has a single scalar component but is a sealed variant, so it stays an object
(`{"@kind":"ChoosesPlanet","planet":"char"}`) rather than collapsing to a bare id.

**New outbound shapes:** the composite id `ConquestPointTokenId {owner, index}` (on
`ConquestPointTokenPlaced`, and keying the view's new `conquestPointTokens` map), and the plain record
`ArmedLeadershipEffect {window, planets[]}` (on `LeadershipCardArmed` and in each player's new
`armedLeadershipCards`). The view also gains `transportImmunity`, a `PlayerId → int` map, which encodes
as an entry array like every map. One event pair is asymmetric: raw `FreeBuildClaimed {order}` is
redacted on the stream to `FreeBuildClaimed {owner}`, the same narrowing `WorkersBuilt`/
`TransportBuilt` already get. All the other new events are fully public, and their redacted
form is the raw shape.

**Pin `5124302` → `401b8b1` (rulesEngine #38, the Desperate Measures Event card):** one more command,
`UseDesperateMeasures {player, order, card}` (110 → 111), played on a revealed special order in place
of `ExecuteOrder`, so it is its own top-level command like `UseDoubleTime` rather than a
`PlayEventCard` resolution. One more event, `DesperateMeasuresUsed {player, card, order}` (201 → 202),
redacted verbatim. Catalog schema 74 → 75.

**Pin `401b8b1` → `6e614ce` (rulesEngine #39–#42, four BW11 Event cards):** catalog schema 75 → 79,
Rejection count unchanged at 205. Still no codec machinery — one `CommandCodec` line.

| Engine PR | Wire change |
| --- | --- |
| #39 Subtle Planning | New command `UseSubtlePlanning {player, card}` (111 → 112), played while the Leadership choice is open to defer your own choice until the others reveal. New event `SubtlePlanningUsed {player, card}`, redacted verbatim. |
| #41 Heroic Strategy | No command or event. `Skirmish` (in the battle frame of the view) gains a trailing `revealedFinalHealth`, a `BattleSide → int` map (an entry array like every map), empty until `SkirmishCardsRevealed` folds. New catalog `EventCardEffect.GrantsBattleAbilities` and `GainCondition` branches `OwnFrontLineIsAnyHero`, `ExceedsOpposingHealthBy {margin}`, `AnyOf {anyOf[]}`. |
| #40 Fortified Position | New `EventCardResolution` branch `DefendOrderChoice {planet, areaIndex}` on `PlayEventCard`; the card reuses `DefendOrderBegan` and the existing Defend commands from Regrouping Step 8. `Frame.DefendFrame` gains a **leading** `player` field: `{player, planet, areaIndex, movedThisOrder[]}`. |
| #42 Inspiring Leadership | New `EventCardResolution` branch `ExecuteLeadershipCardChoice {card, placements[]}`, each placement a plain record `{planet, areaIndex, destroyedForFigure: UnitId \| null}` (no `@kind`). New event `UnusedLeadershipCardExecuted {player, eventCard, card, keptInPlayArea}`, redacted verbatim (202 → 204 with Subtle Planning's). |

**Pin `41fbf06` → `42a5e5d` (rulesEngine #46, Collateral Damage after all skirmishes):** Collateral
Damage is now triggered during a skirmish but chosen only once every skirmish of the battle has
resolved (attacker's entries first). Event `CollateralDamageChoiceAwaited` is removed and replaced by
`CollateralDamageTriggered {order, triggered}` and `CollateralDamageResolved {order, resolved}` (204 →
205), where `triggered`/`resolved` is the plain record `TriggeredCollateralDamage {skirmishIndex,
side}`; both are redacted to `{skirmishIndex, side}`. The battle frame gains a trailing
`triggeredCollateralDamage` array of those records, and `AbilityPause.Kind` loses
`COLLATERAL_DAMAGE`. `ChooseCollateralDamageTarget`'s shape is unchanged, so no codec line moves;
Command, Rejection and catalog schema are unchanged.

**Pin `42a5e5d` → `c97ca3f` (rulesEngine #47–#55):** `UseRetreatEventCard` gains a trailing
`units` array, the player's survivor priority order when the destination can't take every unit
(empty for the engine's default order). New rejection `UnitAlreadyInArea {unit, planet,
areaIndex, rule}` for a move into the area a unit already stands in (205 → 206). Event surface and
catalog schema are unchanged.

**Optional rules (rulesEngine #72):** new commands `ExecuteOrderRemovingToken {player, order}` and
`TakeOwedResourceTokens {player, tokens}`, seven new events and two new rejections, all described in
the engine's own `docs/api-reference.md` §3.20/§5.11. `Player` gains `lostComponents` and the
Regrouping frame `owedResourceTokens`. A ruleset whose options don't go together, or don't fit the
number of players, is refused at bootstrap with `400` (at startup, when it comes from `SCBG_RULESET`).

**Forfeits:** new command `Forfeit {player}`, never listed in `GET /api/legal-commands`, new events
`PlayerForfeited {player}` and `PlanningTurnsDropped {player}`, new rejection `NotInTheGame {player,
rule}`, and `GameState.forfeited`; `EliminatedPlayerPiecesRemoved` gains `bases`. See the engine's
`docs/api-reference.md` §3.22 for when the game ends and when the pieces go. Afterwards
`POST /api/commands` answers `409` to that seat and `GET /api/legal-commands` lists nothing; it may
keep watching. The server makes the decisions the seat still owes, and ends the game once only AIs are
left: they forfeit too, those behind first.

**Undo** (the option `UNDO` in the ruleset): new command `Undo {player}`, never listed in
`GET /api/legal-commands`; `undoableMoves` in the view says how many moves the seat can take back. New events
`UndoPointSet {player}`, `UndoPointsCleared {}` and `MoveUndone {player}`, new rejection `NothingToUndo
{player, rule}`. After `MoveUndone` only the view says what the board looks like. See the engine's
`docs/api-reference.md` §3.23. Undoing gives no time back, and answers `409` while the server makes random
moves for the seat. Bug reports leave out `GameState.undoPoints`.

**Unused orders**: a Build or Mobilize order that did nothing draws an Event card when it ends, and
`endingOrderDrawsEventCard` in the view says so while it is open. `PassResearchStep` no longer skips the
Combat cards. `LiftBase` is listed only once a unit has moved in the order (rejection
`NoUnitMovedYet {order, rule}`). See "Unused orders" in the engine's `docs/api-reference.md`.

**AIs choose last** (the option `AI_FACTIONS_LAST` in the ruleset): new command `MoveFactionChoice {player,
last}`, never listed in `GET /api/legal-commands`, new event `FactionChoiceMoved {player, last}`, new rejection
`FactionChoiceNotMovable {player, rule}`, and `choosingFactionLast` in the Setup frame. The server sends the
command itself when it is told who plays a seat; an AI may also send it, in case the server doesn't know yet
that it is one. See the engine's `docs/api-reference.md` §3.24.

**Teams choose factions** (the option `TEAMS_CHOOSE_FACTIONS`, only with `TEAM_PLAY`): `ChooseFaction` is legal in a
team game, where factions are dealt otherwise. Nothing new on the wire.

**Faster Survival** (the option `FASTER_SURVIVAL`, only with `SURVIVAL`): three bases each for the entire game.
Nothing new on the wire.

**Ambiguous rules and official FAQ:** new event `ExtraEventCardExecutionChanged {player, available}`, new
rejections `MindControlledUnitUsesOwnersDeck {skirmishIndex, rule}` and `TeamWouldHoldEveryArea {planet, rule}`.
Several "The End Draws Near" cards carry one resolution between them in `PlayEventCard`. See the engine's
`docs/api-reference.md`, "Ambiguous rules and official FAQ".

**Eliminated players:** nobody waits for them any more. New events `RegroupingDecisionsDropped {player}`,
and `LeadershipCardDecisionLapsed {player, card}` for a card choice the board no longer allows.
>
> **Engine M11 introduced the first inbound `org.pcollections`-typed fields**: `PlayEventCard.cards`
> (`PVector<EventCardId>`, replacing the old single `EventCardId card`) and `UseSpecializedStrategy.
> cards` (`PSet<CardId>`). Both encode as a plain JSON array (§4 value encoding rules below), exactly
> like a `List`/`Set` — the wire shape is unchanged; only the server-side reconstruction needed a
> raw-type conversion (`IdCodec` converts to `TreePVector`/`HashTreePSet` ahead of the generic
> `Collection` branch, because `PVector extends List` / `PSet extends Set` type-check against it but
> don't construct correctly through it). Two more `PVector`/`PSet` fields live one level down, inside
> `EventCardResolution` — see "Two nested sealed unions" above.

**The scenarios (engine BW14):** three commands, `PickUpScenarioItem {player, order, item, unit}`,
`ChooseScenarioEventCards {player, cards}` and `RepairBunker {player, order, card, payment}` (114 →
117), six events and five rejections, described in the engine reference §3.21. `PlaceStartingForces.
transportRoute` may be absent, and `PlanningPhaseBegan` has a `round`.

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
command). An `Optional` component may be absent/null, and `GainUnitsChoice.destroyed` may be absent. Well-formedness only — legality is the engine's
job (a well-formed-but-illegal command becomes a `Rejection` / `422`).

> **Note:** this outbound codec's `@kind`/`@type` tagging differs from the engine's own
> `CatalogExporter`, which uses a plain `"kind"` key and is used *only* for `GET /api/catalog`. Events,
> views, rejections, and commands use `@kind`/`@type`.

### Examples

**Submit a command** (`type` field coexists with the `@type` discriminator — exactly the collision the `@` prefix protects):
```json
{ "@type": "PlaceOrder", "player": "player1", "type": "BUILD", "planet": "char", "special": false }
```
Single-field: `{"@type":"DeclineEventCards","player":"player1"}`.

**Nested sealed union** (`PurchaseBuildingOrModule` with an `Upgrade`; payment `Map` as entries):
```json
{ "@type": "PurchaseBuildingOrModule",
  "player": "player1",
  "order": { "owner": "player1", "type": "MOBILIZE", "special": false, "index": 0 },
  "upgrade": { "@kind": "Building", "id": "terran_barracks" },
  "payment": { "workers": [ { "key": { "@kind": "AreaResourceCardId", "planet": "char", "areaIndex": 0 }, "value": 1 } ], "tokens": [] },
  "useSpecialDiscount": false }
```

**`PlayEventCard` with a resolution** (engine M11: `cards` a `PVector<EventCardId>`, `resolutions` a
`Map<EventCardId, EventCardResolution>` — the resolution nests a second sealed union inside the
command, tagged `@kind` just like `Upgrade` above):
```json
{ "@type": "PlayEventCard",
  "player": "player1",
  "cards": [ 9 ],
  "resolutions": [ { "key": 9, "value": { "@kind": "GainUnitsChoice", "optionIndex": 0, "planet": "char", "areaIndex": 0, "destroyed": [] } } ] }
```
A card that needs no resolution (most of them) simply has no entry in `resolutions` — it is never
required to be present with a placeholder value.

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
The `Rejection` surface is 119 variants as of engine `e16f7ae` (up from 118 at M11.6, up from 96 at
engine M10.1, itself up from 94 at engine M9 — two of the M10.1 additions were `BuildingLevelSkipped`
(`{"track":...,"currentLevel":...,"attemptedLevel":...,"rule":...}`) and
`InvalidTechRequiredUnitDestroyCost` (`{"requiredType":...,"requiredCount":...,"rule":...}`), both
tied to `BuildUnit`'s new `destroys` field above). The 22 further M10.2–M11.6 additions (research,
special orders, and every event-card family), plus `e16f7ae`'s own gap-fix addition,
`UnitAlreadyMovedThisOrder` (`{"unit":...,"rule":...}` — `Command.MoveUnit`/`TransportUnit`/
`UseRecall` named a unit already relocated once this Mobilize order, closing a transport-then-move
chain that could otherwise bypass Air Support's Limited Orbital Defense), encode/decode with no new
codec code, same as every other `Rejection` — outbound is fully generic, so a new `Rejection`
variant is only ever a count change here, never a code change.

### Redaction boundary

`OutboundJson` is only ever handed a `RedactedEvent`, `PlayerView`, `Rejection`, or the catalog —
each already blanks/omits hidden info and the `Rng` by construction. No code path ever serializes a
raw `Event` or raw `GameState` **to a seat**.

> Two paths do serialize raw values, and neither answers a client: the persistence archive
> (`game_event`, write-only from this server) and the bug-report issue body ([§7](#7-bug-reporting)),
> which carries full unredacted state to a maintainer's GitHub tracker on purpose. Nothing in any
> `/api` response changes.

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

## 7. Bug reporting

A player types what went wrong; the server files it as a GitHub issue. The whole game is attached,
unless that would give hidden cards away.

### Is it even on?

**The feature is off unless the server was configured for it**, and that is the normal state — every
dev loop and the entire test suite run with it off. A client must therefore ask before showing the
tab:

```bash
curl -s $BASE/api/bug-report/config | jq
# { "apiVersion": 1, "enabled": false, "maxTextChars": 8000, "maxRequestBytes": 131072 }
```

`enabled:false` ⇒ hide the tab; `POST /api/bug-report` would answer `503`. The response deliberately
carries **no** repository, owner or token — a client that knew where reports go would know whose
account they go through. `maxTextChars`/`maxRequestBytes` are advisory copies of the server's caps so
a UI can show a character counter instead of discovering the limit by being rejected.

The two environment variables behind this are `SC_BUGREPORT_GITHUB_REPO` and
`SC_BUGREPORT_GITHUB_TOKEN` — see [design ch. 4](design/04-http-api.md#bug-reporting-post-apibug-report).

### Filing a report

```bash
curl -s -X POST -H "Content-Type: application/json" -H "Authorization: Bearer $TOKEN" \
  -d '{"text":"The board goes blank right after I press Execute.",
       "client":{"userAgent":"...","appVersion":"1.4.2","seat":"raynor","screen":"1920x1080"},
       "eventLog":["[12] OrderPlaced raynor","[13] OrderRevealed raynor"]}' \
  $BASE/api/bug-report | jq
# { "apiVersion": 1, "url": "https://github.com/acme/widgets/issues/57", "number": 57 }
```

| Field | Required | Notes |
|---|---|---|
| `text` | **yes** | The user's freetext. Non-blank, at most **8 000 characters**. Over the limit is a `400`, never a silent shortening — nobody but the reporter can decide which half of a description matters. |
| `client` | no | Free-form JSON (user agent, app version, seat, screen…). Reproduced in the issue, never interpreted, so a client can add a field without a server release. Clipped at 4 000 rendered characters, and the clip is stated. |
| `eventLog` | no | Array of strings: the log lines the user actually saw. Labelled in the issue as the *client's* view. |

A report needs a seat of the game: without a valid Bearer token it is a `401`. The issue names the seat.

### Limits

| Limit | Value | On breach |
|---|---|---|
| Request body | 128 KiB | `400` — checked against `Content-Length` *before* the body is read |
| `text` | 8 000 characters | `400` |
| Reports per seat per 10 min | 5 | `429` + `Retry-After` |
| Reports per server per 10 min | 30 | `429` + `Retry-After` |

The rate limit exists because this is the only endpoint that writes to a *third party's* system.

### What the issue contains

> **The issue carries the server's FULL, UNREDACTED game state** if the game is over, or if GitHub
> says that the repository is private. Otherwise it only has the facts of point 2 without the seed,
> the reported text and the client context: a player could read it while the game is still on.

Title: `[bug report] <first line of the report, shortened>`. Body, in order:

1. A warning that it holds the unredacted state.
2. A table of **server-authoritative** facts: `gameId`, reporter, timestamp, round/phase, current
   player, seats, ruleset, **RNG seed**, journal watermark and entry count, catalog `schemaVersion`,
   engine build and server build.
3. **The reported text**, verbatim, in a fenced block sized so nothing inside it can close the block
   early and forge a server-assembled section.
4. **The client context**, reproduced as JSON and labelled untrusted.
5. **The client's event log — the reporting player's REDACTED view.** What that one seat could see.
   Labelled unmistakably, because reading a redacted slice as ground truth makes hidden state look
   like corrupt state.
6. **The server state — FULL and UNREDACTED.** The complete authoritative `GameState` as JSON, taken
   from the raw state snapshot and never through `Engine.viewFor`.
7. **The server event log — FULL and UNREDACTED.** Every committed command from the journal in `seq`
   order with the **raw `Event`s** it produced (not the `RedactedEvent`s the live feed carries), each
   stamped with its own `seq`. Together with the seed record in (2) it replays the game exactly.

If the assembled report exceeds GitHub's 65 536-character body limit, the bulk is trimmed in a fixed
priority order — **the user's own words are never touched**, then the full state, then the journal,
then the client's log — and **every trim is stated in the issue with exact counts**. Log entries are
dropped oldest-first (a bug is about what happened last); the state blob is clipped at the end and
labelled as no longer valid JSON. A truncated log that looks complete is worse than an obviously
clipped one.

The GitHub token never appears in a response body, in the issue, in an error message or in a log
line. Upstream error text is quoted back (it is what diagnoses a bad token or an archived repo) with
the credential scrubbed out of it.

---

## 8. See also

- [**Engine API reference**](../../rulesEngine/docs/api-reference.md) — the exact shape of every
  command, event, state record, and catalog type carried over this API.
- [`quickstart.md`](quickstart.md) — drive a full game over `curl` in a few minutes.
- [`architecture.md`](architecture.md) and [`design/`](design/README.md) — the as-built design
  (concurrency, serialization, streaming, persistence, auth, engine coupling).
