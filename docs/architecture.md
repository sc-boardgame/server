# Single-Game Server — Architecture (first draft)

This document designs a server that wraps **one** instance of the `rulesEngine` and exposes web
endpoints to **control** and **observe** that single game. It is a first draft: it commits to a
shape and a rationale, but leaves clearly-marked open questions where a decision depends on
either a product choice or an engine change that hasn't happened yet.

![Single-Game Server detailed architecture diagram](architecture-diagram.png)

Read [`rulesEngine/docs/architecture.md`](../../rulesEngine/docs/architecture.md) first — this
document assumes its state model, the `Engine` facade (§3), the decide/apply split (§3.1), the
flow machine (§5), the view projector (§6), the command-log persistence model (§7), and the
catalog export (§11). Section references below (§N) point into *that* document unless noted.

---

## 1. What the engine gives us, and what it deliberately doesn't

The server is a shell around a pure core. Knowing precisely where the core stops is the whole
design, so start there.

**The engine's entire public surface is one facade** (`engine.Engine`, §3):

```java
ReduceResult   reduce(GameState state, Command command);   // pure: (state, command) -> {state, events} | rejection
PlayerView     viewFor(GameState state, PlayerId player);   // redacted snapshot, for bootstrap/reconnect (§6)
List<Command>  legalCommands(GameState state, PlayerId player);
```

Plus the sealed public value types those traffic in: `Command`, `Event`, `Rejection`,
`ReduceResult` (`Reduced(state, events)` | `Refused(rejection)`), `PlayerView`, `RedactedEvent`
+ `EventRedactor.redact(event, viewer)`, and the static `Catalog` (+ `CatalogExporter.toJson`).

**Five properties the engine guarantees, that the server gets to lean on:**

- **`reduce` is pure and deterministic.** No I/O, no mutation of input, all randomness via a
  seeded `Rng` carried *in* `GameState` (§1, §4). The server can call it from anywhere, cache
  nothing, and replay it.
- **`GameState` is an immutable, `Serializable` value** built on structure-sharing persistent
  collections (PCollections). Consecutive states share structure; snapshots are cheap; the whole
  thing round-trips through Java serialization (proven by `GameStateSerializationTest`).
- **Events are the observe channel.** Every `reduce` emits typed `Event` deltas expressive enough
  that a client can update its UI from the event alone (§3.1). The steady-state client feed is
  *redacted* events; `viewFor` is only for bootstrap/reconnect (§6).
- **Redaction is centralized and per-player.** `EventRedactor` and `PlayerView` are the two
  channels, built from one "who can see what" mechanism so they can't drift (§6).
- **Validation is `legalCommands`.** A command is legal iff it appears in `legalCommands`; the
  engine re-checks in `decide` and returns a typed `Rejection` carrying the governing `RuleId`
  otherwise (§3).

**Four things the engine deliberately does NOT provide — these are the server's job:**

1. **No state ownership / lifetime.** The engine holds nothing between calls. *Something* must
   own the current `GameState`, feed it into `reduce`, and keep the result. That something is
   this server. (The engine's `persistence` package is an empty, deferred placeholder — §7, M11.)
2. **No wire format for commands/events/views.** Only the *catalog* has a JSON exporter (§11).
   `Command`/`Event`/`RedactedEvent`/`PlayerView`/`Rejection` are in-JVM Java types with no
   serialization contract. Defining the HTTP/JSON boundary is entirely the server's work.
3. **No networking, sessions, identity, or auth.** `PlayerId` is just a leader name (§4). There
   is no notion of a connection, a seat, a token, or "who is allowed to act as Kerrigan."
4. **No wire-level game *provisioning*, even though game *creation* now exists.** Real interactive
   Setup landed at engine M6, so a game can now be created from scratch entirely in-JVM:
   `GameState.newGame(players, ruleset, seed)` is a public **main-source** factory (not a test
   fixture) that returns a fresh pre-game state sitting on `Frame.SetupFrame`, and the whole Setup
   sequence — faction choice, planet/base placement, forced routes, z-axis, starting forces — is
   then driven through ordinary `Engine.reduce` commands like any other phase. What the engine
   still does *not* provide is the *server-side* provisioning around that: turning an HTTP request
   into a `newGame` call, minting seats, and exposing the Setup command flow over the wire. (A
   hand-built fixture, `GameStateBuilder`/`GameStateFixtures`, still exists for standing up a
   specific *mid-game* state in a test — but it lives in the engine's **test** sources, so it is
   not on the server's compile classpath; §9.)

Everything below is the server filling exactly those gaps — and nothing more.

---

## 2. Process & concurrency model

**One OS process hosts exactly one game.** The process's identity *is* the game's identity. A
future manager starts it, hands it its game parameters (`{players, ruleset, seed}` for
`GameState.newGame`, or a serialized state / journal to resume) and the seat credentials, and
routes players to its address. When the game ends, the process can be reaped.

### 2.1 The `GameHost` — the single stateful object

All mutable server state lives behind one component, tentatively `GameHost`, holding:

- the immutable `Catalog` (fixed for the process's life; the `Engine` is constructed with it);
- the `Engine` instance (`new EngineImpl(catalog)` — itself stateless);
- an `AtomicReference<GameState> current` — the one authoritative state;
- the **append-only command journal** (see §7): the ordered `(seq, Command, events, rngAfter)`
  records that produced `current`;
- the set of connected **subscribers** (per-player event sinks), each with its delivery cursor.

`GameHost` is the only thing in the server that mutates. Everything else is stateless request
handling over it.

### 2.2 Single-writer, many-reader

The engine's authority model needs commands applied in one total order. We get that for free by
making **writes single-threaded** and exploiting `GameState`'s immutability for **lock-free
reads**:

- **Writes** (`reduce`) go through a single serialized pipeline — a single-threaded executor / an
  actor mailbox / a `synchronized` critical section. Only one `reduce` runs at a time; it reads
  `current`, computes the next state + events, and atomically publishes the new `current`. This
  is the *only* place `current` is written. It also assigns the global event sequence numbers
  and appends to the journal, so ordering is defined in exactly one spot.
- **Reads** (`viewFor`, `legalCommands`, status) take the `current` reference (one volatile read)
  and compute against that immutable snapshot on the request thread, with **no lock**. Because
  `GameState` never mutates, a reader can never observe a torn state; at worst it reads a
  slightly stale-but-consistent snapshot, which for a bootstrap/legal-move query is fine.

This is the cheapest correct model available and it falls directly out of the engine's purity +
immutability guarantees. No game-level locks, no read-write contention, no risk of two commands
interleaving.

> **Why not just `synchronized` everything?** Reads (`legalCommands`, `viewFor`) can be
> comparatively expensive and are the common case for observers. Serializing them behind the
> write lock would let one slow bootstrap stall command processing. The immutable-snapshot read
> path avoids that with no added complexity.

### 2.3 The command pipeline, end to end

```
HTTP POST /commands (JSON + seat token)
      │
      ▼
[decode] JSON ──▶ Command            (§4 command codec; reject 400 on malformed)
      │
      ▼
[authorize] seat token ──▶ PlayerId; assert command.player() == that PlayerId  (§6)
      │
      ▼   (enqueue onto the single writer)
[reduce] EngineImpl.reduce(current, command)
      │
      ├── Refused(rejection) ─────▶ respond 409/422 + Rejection JSON (RuleId included)
      │
      └── Reduced(next, events)
              │
              ├── assign seq numbers, append (seq, command, events) to journal
              ├── publish next as `current` (atomic)
              └── fan out: for each subscriber s, redact each event for s.player and enqueue
      │
      ▼
respond 200 + the events redacted for the *caller's* own player
```

The fan-out step (§5) is what turns one `reduce` into the observe channel.

---

## 3. Module & build layout

The server is a **separate Gradle project** from the engine, depending on the engine as a
library. It lives in this `server/` folder, sibling to `rulesEngine/`.

```
server/
  build.gradle.kts          # Java 21+ toolchain, depends on the engine, + HTTP framework
  settings.gradle.kts       # composite/included build pointing at ../rulesEngine
  docs/
    architecture.md         # this document
  src/main/java/
    host/                   # GameHost, the command pipeline, subscriber registry, journal
    http/                   # endpoint handlers / routes (framework-facing)
    codec/                  # JSON <-> Command / Event(Redacted) / PlayerView / Rejection / Catalog
    stream/                 # SSE/WebSocket transport + resumption cursor logic
    auth/                   # seat-token issuance + resolution (minimal)
    bootstrap/              # how the initial GameState is obtained (GameState.newGame / loaded snapshot)
    ServerMain.java         # wires a GameHost to an HTTP server and starts listening
```

**Dependency rule (the load-bearing one):** the server depends on the engine **only** through
`engine.Engine` and the public sealed types listed in §1. It must not import anything under
`engine.reduce.*`, `engine.reduce.decider`, `engine.reduce.applier`, or otherwise reach past the
facade. This is what lets the engine keep refactoring its internals across milestones without
touching the server. A ban is enforceable by an ArchUnit test (or a simple import-scanning test)
in the server's own suite.

**Engine linkage:** use a Gradle **composite build** (`includeBuild("../rulesEngine")`) during
development so engine changes are picked up without publishing, with the option to pin to a
published/versioned engine jar later once the engine stabilizes. The engine currently targets a
Java 24 toolchain; the server should match (or at least not exceed the engine's) toolchain.

### 3.1 HTTP framework choice

The engine project is deliberately lean (it hand-rolled its own JSON in `CatalogExporter` rather
than take a dependency, and chose PCollections because it "does just the one job the design
needs"). The server should honor that ethos but does have genuine needs the engine didn't:
bidirectional JSON, SSE/WebSocket, routing.

**Recommendation: a lightweight embedded server — Javalin (on Jetty) — over Spring Boot.**

- Javalin is small, has first-class SSE and WebSocket support (needed for the observe channel),
  embedded-by-default (fits one-process-per-game), and adds little ceremony.
- Spring Boot's DI/auto-config weight buys little here: one game, a handful of endpoints, one
  stateful object. Its footprint works against the fast-startup that the per-game-process model
  wants (the manager may spawn these frequently).
- The built-in `jdk.httpserver` is dependency-free but has no SSE/WebSocket ergonomics; viable if
  we want zero deps and are willing to hand-roll streaming.

This is a reversible decision — the framework touches only the `http/` and `stream/` packages;
`host/` and `codec/` are framework-agnostic.

**JSON library:** unlike the engine's one-directional catalog export, the server needs *inbound*
parsing (commands) and richer outbound shapes, so a real library (Jackson) is justified here
rather than extending the hand-rolled JSON model. See §4 for how it handles sealed types.

---

## 4. The serialization boundary (the largest net-new subsystem)

The engine gives us typed Java values; clients speak JSON. Defining that mapping is the server's
single biggest chunk of original work, and it must survive an engine whose `Command`/`Event`
sealed hierarchies grow at nearly every milestone.

### 4.1 Outbound (engine → client): reflection-driven, following `CatalogExporter`

For everything the server *emits* — `RedactedEvent`, `PlayerView`, `Rejection`, and the
`Catalog` — prefer **generic, reflection-driven serialization over the record/sealed structure**,
exactly the approach and rationale the engine already committed to for `CatalogExporter` (§11):
walk record components, tag sealed subtypes with a `"kind"` discriminator, unwrap single-field id
records to bare scalars. Jackson can do this with a polymorphic type resolver keyed on the
sealed subtype's simple name, so we don't hand-write a serializer per event.

- **Why generic, not per-type DTOs:** the `Event`/`RedactedEvent` hierarchies grow at nearly
  every milestone — they already stand at **54 `Event` variants** as of engine M8.1, and combat
  proper (M8's battle-step events) and keywords (M9) will add many more. A hand-written DTO+mapper
  per variant goes stale silently the moment the engine adds a battle event, a keyword event, etc.
  Reflection over record components includes every new field/variant *by construction* — the
  identical failure mode `CatalogExporter` was made generic to avoid. New engine event → it just
  serializes. (`Class::getPermittedSubclasses` over the sealed `Event`/`RedactedEvent` is also
  what the drift-guard contract test in §4.3 counts, so the two stay locked together.)
- **The catalog specifically:** don't re-implement it. Call `CatalogExporter.toJson(catalog)`
  in-process and serve the result; it already produces a stable, versioned
  (`CATALOG_SCHEMA_VERSION`) JSON dump from the same `Catalog` instance the `Engine` uses (§11).
  This is a runtime-callable public method, not just a build task.
- **Redact before serialize, always.** The server serializes `RedactedEvent` (from
  `EventRedactor.redact`) and `PlayerView` — never a raw `Event` or raw `GameState`. There is no
  code path that serializes an un-redacted domain value to a client. (A raw-state debug/admin dump
  is a separate, access-controlled concern — §8.)

### 4.2 Inbound (client → engine): a small command codec registry

Deserialization is harder than serialization: JSON must be turned back into a specific sealed
`Command` record, with a discriminator selecting the variant and each field parsed to its typed
id (`OrderId`, `PlanetId`, `ResourceCardId`, `UnitDefId`, …). Reflection can drive most of this
too (Jackson polymorphic deserialization keyed on a `"type"` discriminator matching the record's
simple name, with id records reconstructed from their scalar), but inbound *must* be strict:

- A malformed or unknown command shape is a **400**, never a partial/guessed `Command`.
- Typed ids that don't resolve against the catalog/state are rejected at decode time where cheap,
  otherwise they flow to `reduce` and come back as a typed `Rejection` (which is fine — the
  engine is the authority on legality; the codec only guarantees *well-formedness*).
- The codec is the **one** place that enumerates command variants. There are already **26
  `Command` variants** as of engine M8.1 (Setup's `ChooseFaction`/placement/`PlaceStartingForces`,
  Planning's `PlaceOrder`, Execution/Build's construction+destruction set, Mobilize's
  `MoveUnit`/`TransportUnit`/`LiftBase`, …), and M8's battle commands are still to come. When the
  engine adds a `Command`, this registry is the single file that changes — a deliberately small,
  well-tested seam. The sealed-subtype contract test (below) makes forgetting to add one a build
  failure rather than a runtime surprise.

### 4.3 A contract test guarding drift

Mirror the engine's own `RuleIdRegistryTest`/`CatalogExporter` golden-file discipline (§9, §11):
a server test that reflects over the engine's `Command` and `RedactedEvent` permitted-subtypes
(`Class::getPermittedSubclasses`, since they're sealed) and asserts the codec handles every one.
The moment the engine adds a variant the codec doesn't cover, the server build fails with a clear
message — no silent gap where a new command is un-decodable or a new event is un-serializable.

### 4.4 Wire schema, versioned

- Every payload carries a schema/version tag (reuse `CATALOG_SCHEMA_VERSION` for the catalog;
  a small `apiVersion` — `1` as of S2 — for the command/event envelope).
- Sealed variants serialize as `{"@type"/"@kind": "<SimpleName>", ...fields}` — inbound commands use
  `@type`, every other sealed union uses `@kind`. **The keys are `@`-prefixed** (updated at S2 from the
  original bare `"type"`/`"kind"`): real engine components are named `type` (`Command.PlaceOrder`) and
  `kind` (`RedactedEvent.GameEnded`, `Frame.GameOverFrame`), so a bare discriminator key collides with
  a field and is silently dropped/misread. `@` is not a legal Java identifier, so it can never collide.
- Composite/opaque ids serialize per the engine's own catalog convention (`CardId(47)` → `47` for a
  single-component non-sealed id; composite ids like `OrderId`/`UnitId`/`RouteEndpoint` as objects; the
  sealed `ResourceCardId` as an object tagged with `@kind`) for consistency between the catalog dump and
  the live event/command feed. `Map`s with composite-id keys serialize as an array of `{key,value}`
  entries (a composite id can't be a JSON object key).

---

## 5. The observe channel — event streaming, ordering, resumption

Observing the game = receiving the same redacted event deltas a player's own commands produce,
plus everyone else's, in the one global order the writer assigned.

### 5.1 Global sequence numbers

The single writer (§2.2) stamps every emitted `Event` with a **monotonic global `seq`** as it
appends to the journal. This total order *is* the command-log order, so it's replayable and
stable. A batch from one `reduce` gets a contiguous run of seqs (a multi-event command — e.g. an
obstruction cascade, or `OrderReturned` + `RegroupingPhaseBegan` — emits several).

### 5.2 Per-subscriber redacted delivery

Each connected client subscribes as a specific `PlayerId` (its seat, §6). On each committed
batch, the fan-out step redacts every event for that subscriber's player
(`EventRedactor.redact(event, viewerPlayerId)`) and enqueues the `(seq, redactedEvent)` to that
subscriber's sink. Redaction is per-viewer, so two players legitimately see different projections
of the same `seq` (e.g. an opponent's `OrderPlaced` type is hidden — §6).

### 5.3 Transport: SSE (primary), WebSocket (optional)

- **Server-Sent Events** is the natural fit for a one-way redacted-event feed: HTTP-native,
  auto-reconnecting, and carries a built-in resumption token (`Last-Event-ID`). Recommended as
  the primary observe transport. `GET /events` streams `id: <seq>\n data: <redacted event JSON>`.
- **WebSocket** is optional, for clients that want a single duplex socket (send commands + receive
  events over one connection). It carries the same redacted feed; commands over WS map to the same
  pipeline as `POST /commands`. Not required for a first draft.

### 5.4 Reconnection & catch-up — leaning on replayability

A client that drops reconnects with the last `seq` it saw (`Last-Event-ID`):

- **Recent enough:** the server replays `(seq > lastSeen)` redacted events from a retained window
  (the journal + a bounded in-memory redacted-history ring, or re-redacting from the journal's
  raw events). The client resumes exactly where it left off.
- **Too far behind / cold client:** the server tells it to **re-bootstrap** — fetch a fresh
  `viewFor` snapshot (§6's stated purpose) and then resume the live feed from the snapshot's
  `seq` watermark. This is precisely the split the engine's §6 designs for: steady-state = event
  deltas, bootstrap/reconnect = `viewFor`.

Because the journal is the durable, re-foldable truth (§7), the catch-up window is a tuning
choice, not a correctness one — worst case is always "re-bootstrap from `viewFor`."

---

## 6. Identity, seats, and authorization

`PlayerId` is a leader name; the engine has no notion of *who* is allowed to act as that leader.
The server adds the thinnest possible layer:

- **Seats.** At game creation, the (future) manager — or, today, the bootstrap step — knows the
  set of `PlayerId`s in the game and mints one opaque **seat token** per player. A token binds a
  connection to exactly one `PlayerId`.
- **Authorization on control.** `POST /commands` requires a seat token; the server resolves it to
  a `PlayerId` and **rejects any command whose `player()` field isn't that seat's player** (403).
  This is the one authz rule that matters: you may only issue commands as yourself. The engine
  still independently checks legality — the token check is orthogonal, guarding *impersonation*,
  not *rule legality*.
- **Authorization on observe.** A seat token also selects the redaction viewpoint for the event
  stream and `viewFor`: you observe the game *as your player*, seeing your own hidden info and
  nobody else's.
- **One seat, two players.** In the scenario Trump Card the Jim Raynor player also decides for the
  Overmind nobody plays. While `Engine.actingAs` says so, his seat gets the Overmind's view and legal
  commands, and commands with the Overmind's `player` are accepted from it. The event stream stays his own.

### 6.1 The spectator problem (open question)

The engine's redaction is strictly per-`PlayerId`: `viewFor(state, player)` and
`EventRedactor.redact(event, player)` both *require* a real player as the viewpoint. There is no
"public only" viewpoint for a pure spectator (a caster, an observer, a replay viewer).

Options, in rough order of preference:

1. **Engine addition (cleanest, needs an engine change):** introduce an explicit spectator/public
   viewpoint in the engine's view layer — a redaction that reveals only what *every* player can
   see (no hands, no face-down orders, no drawn event cards). This belongs in the engine because
   "what is public" is a rules judgment (`PLAN-BG-060`, `EXEC-BG-060`, …), the same reason
   redaction lives there and not in the server (§6). Worth raising with the engine as a small,
   well-scoped request.
2. **Interim server-side public projection:** until then, the server can derive a public view by
   redacting for one player and additionally stripping *that player's own* private info — but this
   is fragile (it re-implements a redaction judgment the engine owns) and should be treated as a
   stopgap, explicitly not the real answer.
3. **No spectators yet:** ship player-only, defer spectating to whenever option 1 lands.

**Recommendation:** design the API so a viewpoint is always an explicit parameter (a seat token
today), reserve a `spectator` pseudo-viewpoint in the wire contract, and pursue option 1 with the
engine rather than baking option 2 in.

### 6.2 Trust model

For a first draft, assume the server sits **behind a trusted manager / gateway** (not exposed
raw to the internet): seat tokens are bearer tokens over TLS, issued by the provisioning step,
with no user accounts of their own. Real authentication/identity is a manager/gateway concern,
consistent with the scope split. Keep the token check pluggable so the manager can later supply
signed/short-lived tokens without changing handler code.

---

## 7. Persistence & durability

The engine's own persistence is deferred to M11 (§7) — its `persistence` package is an empty
placeholder. The server implements durability *externally*, and can do so cheaply because it
already has the two ingredients the engine's §7 hybrid calls for: the command journal and cheap
immutable snapshots.

**Model — the engine's §7 hybrid, realized by the server:**

- **Durable source of truth: the append-only command journal.** Each committed `(seq, Command)`
  (plus the resolved `rngAfter` snapshots carried on events, §3.1) is appended to durable storage
  (a file is enough for one game). It is tiny and **re-foldable**: replaying it through
  `Engine.reduce` from the initial state regenerates `current` exactly — the engine's determinism
  guarantee is what makes this work, and it survives an engine bug-fix (re-fold through the fixed
  reducer) exactly as §7 argues.
  - **The "initial state" is itself now just three numbers.** Because `GameState.newGame(players,
    ruleset, seed)` is a deterministic pure factory (§9) and Setup is command-driven, the journal's
    seed record can be `{players, ruleset, seed}` rather than a serialized fixture: the whole game,
    *including* Setup's shuffles, re-folds from `newGame(...)` + the command log with nothing baked
    in. This is strictly better than seeding from a serialized `GameState` (which would freeze a
    then-current `serialVersionUID` and Setup's RNG outcomes into the durable record) and is the
    recommended seed form once M6-based bootstrap is wired.
- **In-memory cache: `current` + a bounded recent-state window** (for O(1) reads, the SSE
  catch-up window, and inspection). Rebuilt by folding the journal on startup.
- **Optional snapshotting:** because `GameState` is `Serializable`, the server may periodically
  persist a full snapshot as a fold-shortcut (avoid replaying a long journal on restart). This is
  a pure optimization over the journal, never the source of truth — matching §7's "snapshots are
  cache, the log is truth" stance, and its warning about baked-in shuffle outcomes.

**First-draft cut:** in-memory journal + `current`, with a single serialized-`GameState` file
written on shutdown/checkpoint, is enough to demonstrate reconnect and crash-recovery. The
durable-file journal is a straightforward, isolated upgrade behind the same `GameHost` seam —
and it deliberately mirrors what the engine will eventually do internally at M11, so the two can
converge later if desired.

---

## 8. Endpoint surface (first draft)

All under `/api`. JSON in/out; the observe stream is SSE. `{player}` viewpoint is always taken
from the seat token, never a query param the caller can spoof.

**Control**

| Method & path            | Purpose                                   | Success            | Failure |
|--------------------------|-------------------------------------------|--------------------|---------|
| `POST /api/commands`     | Submit one command as your seat's player  | `200` + your redacted events for this batch (with their `seq`s) | `400` malformed, `403` wrong player, `409`/`422` + `Rejection` (with `RuleId`) if the engine refuses |

**Observe**

| Method & path             | Purpose                                              | Notes |
|---------------------------|------------------------------------------------------|-------|
| `GET /api/events`         | SSE stream of redacted event deltas for your seat    | `id: <seq>`; resumable via `Last-Event-ID` (§5.4) |
| `GET /api/view`           | Bootstrap/reconnect `PlayerView` snapshot for your seat | Includes the `seq` watermark to resume the stream from (§5.4) |
| `GET /api/legal-commands` | The commands your seat may legally issue right now   | Straight passthrough of `Engine.legalCommands`; drives UI/bots. Note the M4.5 caveat: payment space is unbounded, so this offers one canonical payment per candidate, not all |
| `GET /api/status`         | Lightweight game status: round, phase, whose turn    | All derived from `flow.stack()` (§4/§5); cheap, un-hidden, safe for any seat |
| `GET /api/catalog`        | The static catalog JSON                              | `CatalogExporter.toJson(catalog)`; ruleset-independent (§11), cacheable/immutable |

**Lifecycle / operational (mostly for the future manager)**

| Method & path            | Purpose                                              | Notes |
|--------------------------|------------------------------------------------------|-------|
| `GET /api/health`        | Liveness/readiness for the manager & orchestration   | Trivial |
| `GET /api/meta`          | Game id, seats/players, ruleset, `apiVersion`        | Non-secret metadata |
| `POST /admin/bootstrap`  | Provision the initial `GameState` (`{players, ruleset, seed}` → `GameState.newGame`, or an uploaded serialized state / journal) — see §9 | Admin-only; the seam the manager drives |
| `POST /admin/snapshot`   | Force a durable snapshot                             | Admin-only, ops convenience |

Deliberately **absent**: any endpoint that creates/lists/destroys *other* games (manager's job),
and any endpoint returning un-redacted `GameState` to a normal seat. A raw-state dump, if needed
for debugging, is an admin-only, access-controlled endpoint distinct from `/api/view`.

---

## 9. Game bootstrap

Real interactive Setup (`SET-*`/`GAL-*`) landed at engine M6, so a game **is** now created via
commands. The server's `bootstrap/` package obtains the initial `GameState` in one of three ways,
in descending order of how much this is the intended path:

1. **From scratch, via `GameState.newGame` (the real path).** `GameState.newGame(players, ruleset,
   seed)` is a public **main-source** factory — on the server's compile classpath, unlike the test
   fixtures — that returns a fresh pre-game state whose flow stack opens on `Frame.SetupFrame` with
   *nothing minted yet* (no `Player`, planet, unit, card). The server then drives the entire Setup
   sequence — first-player determination and Event-deck assembly (auto-cascades), faction choice,
   the two-round planet+base placement with forced routes, z-axis routes, and starting forces —
   through ordinary `Engine.reduce` commands, exactly as it drives every later phase. Setup
   commands are just more entries in the §4.2 codec registry; the observe channel streams Setup
   events like any other. This is what "create a game" resolves to today.
2. **From a loaded snapshot.** Deserialize a previously-saved `GameState` (it's `Serializable`) or
   — preferred, because it survives an engine bug-fix — fold a saved journal from its `newGame`
   seed forward (§7).
3. **From a test fixture (test scope only).** `GameStateBuilder`/`GameStateFixtures` stand up a
   specific *mid-game* state directly, which is convenient for server tests that want to start at,
   say, a mid-Execution position without replaying Setup. These live in the engine's **test**
   sources, so they are **not** on the server's main classpath; a server test that needs one either
   drives there via commands from `newGame`, or the server carries its own small builder over
   public state types, or (cleanest) the engine publishes its test fixtures as a consumable
   `test-fixtures` artifact. This is a test-ergonomics decision, no longer a bootstrap blocker —
   see the resolved open question in §12.

`POST /admin/bootstrap` selects among these; the common case is (1): the manager hands in
`{players, ruleset, seed}` and the server calls `newGame`, after which the seated clients play
Setup out over the normal command/observe channels.

> **Caveat — combat is still stubbed (engine M8).** A game driven this way plays a full no-combat
> round today, but a Mobilize into an enemy area resolves through the engine's M7.3 placeholder
> auto-win rather than a real 9-step battle (M8 is only partially landed). The server models none
> of this itself — it relays whatever events the engine emits — so when M8 replaces the stub, the
> server absorbs it as new codec entries flagged by the §4.3 contract test, nothing structural.

> Bootstrap is the most engine-coupled part of the server. It is intentionally isolated in
> `bootstrap/` so that churn stays contained, but note the coupling is now much smaller than this
> section originally assumed: `newGame(players, ruleset, seed)` is a stable public signature, and
> everything past it is the same command flow the rest of the server already handles.

---

## 10. Staying decoupled from an actively-developing engine

The engine will keep changing (M8→M13 remain: real combat, research/modules/special orders,
Event-card effects, the persistence upgrade, Brood War, variants — new commands, events, frames,
whole subsystems). The server survives that by construction:

- **Facade-only dependency** (§3): imports limited to `engine.Engine` + public sealed types;
  enforced by an import/ArchUnit test. New engine *internals* are invisible.
- **Reflection-driven outbound serialization** (§4.1): new `Event`/`RedactedEvent` variants
  serialize with zero server changes.
- **One command-codec seam** (§4.2) + a **sealed-subtype contract test** (§4.3): new `Command`
  variants cause a *compile/test* failure in one known file, not a silent runtime gap.
- **`legalCommands` as the UI/validation contract**: the server never re-derives legality; it
  relays what the engine offers. When the engine's rules change, the server's behavior follows
  for free.
- **Events as the observe contract**: the server never recomputes game logic from state diffs; it
  forwards redacted events. New game facts show up as new redacted events automatically.
- **Isolated bootstrap** (§9): the one genuinely engine-version-sensitive piece is quarantined.

Net effect: routine engine milestones touch, at most, the command codec (one file) and possibly
the bootstrap fixture. Everything else — pipeline, streaming, redaction pass-through, catalog
serving — is inert to engine churn.

---

## 11. Testing strategy

Mirror the engine's layered, evidence-driven testing ethos:

- **Codec round-trips:** `Command` → JSON → `Command` equals the original for every variant;
  every `RedactedEvent`/`PlayerView`/`Rejection` serializes to stable, schema-valid JSON.
- **Sealed-subtype contract tests** (§4.3): reflect over `Command`/`Event` permitted subtypes;
  fail if the codec misses one. This is the engine-drift alarm.
- **Pipeline tests:** submit a command → assert the returned events, the new `status`, and that
  each subscriber received the correctly *redacted* batch (an opponent does not see a hidden
  order's type) — reusing the engine's own redaction expectations from `EventRedactorTest`.
- **Concurrency tests:** hammer the writer with concurrent command submissions and concurrent
  reads; assert total ordering of `seq`, no lost/duplicated events, and that reads never see a
  torn state.
- **Reconnection tests:** drop and resume a subscriber via `Last-Event-ID`; assert exact catch-up
  and correct fall-back to `viewFor` re-bootstrap past the retention window.
- **Journal replay tests:** fold a recorded journal from the initial state through `reduce` and
  assert it reproduces `current` — the server-level analogue of the engine's golden replay tests
  (§7), and the thing that proves durability actually works.

---

## 12. Open questions (call these out before building)

1. **Spectator viewpoint (§6.1).** Needs an engine addition (a public/spectator redaction) for a
   clean answer. Decide: pursue the engine change, ship player-only for now, or accept the
   fragile interim projection. *Recommend: request the engine change; ship player-only meanwhile.*
2. **Main-source fixture access (§9). — Largely resolved.** Production bootstrap no longer needs a
   fixture at all: `GameState.newGame(players, ruleset, seed)` is a main-source factory (engine
   M6), so the server creates real games from scratch and drives Setup via commands. What remains
   is only *test* ergonomics — a server test that wants to start at a specific mid-game state can't
   see the engine's test-scope `GameStateBuilder`. Decide among: drive there via commands from
   `newGame` (always works, sometimes verbose), have the engine publish a `test-fixtures` artifact,
   or carry a small server-side builder over public state types. Not a blocker either way.
3. **Framework (§3.1).** Confirm Javalin vs. plain `jdk.httpserver` vs. Spring — a reversible call
   scoped to `http/`+`stream/`. *Recommend: Javalin.*
4. **JSON library / discriminator convention (§4).** Jackson polymorphic types vs. extending the
   engine's hand-rolled JSON. Pick the `"kind"`/`"type"` discriminator and id-encoding once and
   apply it to both catalog and live feed. *Recommend: Jackson, matching the catalog's id
   encoding.*
5. **Durability depth for the first cut (§7).** In-memory + shutdown snapshot vs. a durable file
   journal from day one. *Recommend: start in-memory + snapshot; add the file journal as an
   isolated upgrade.*
6. **Command submission over WebSocket (§5.3).** Ship SSE-only first, or duplex WS immediately?
   *Recommend: SSE + `POST /commands` first; WS later if a client wants one socket.*
7. **Engine/server toolchain alignment (§3).** Engine targets Java 24; confirm the server matches
   and that a composite build is acceptable for the dev loop.

---

## 13. Suggested first implementation slice

To prove the shell the way the engine proved its spine (a walking skeleton first):

1. **`GameHost` + single-writer pipeline** over an engine `Engine` + a `GameState.newGame`-
   bootstrapped state (§9). No HTTP yet — drive it from a test.
2. **Command codec + contract test** for the currently-existing commands — all **26** variants
   (Setup, Planning, Execution/Build, Mobilize), not just the round-loop set. This is where the
   engine-drift alarm is installed early, before combat (M8) grows the surface further.
3. **`POST /commands` + `GET /api/legal-commands` + `GET /api/status`** over the chosen framework:
   a client can now drive one game from `newGame` through Setup and a full no-combat round.
4. **`GET /api/events` (SSE) + per-subscriber redaction + `seq`**: the observe channel, with two
   seats seeing correctly-divergent redacted feeds.
5. **`GET /api/view` + `Last-Event-ID` resume:** bootstrap and reconnect.
6. **`GET /api/catalog`** via `CatalogExporter`.

That slice exercises every load-bearing decision in this document — the single-writer pipeline,
the codec seam, per-player redaction on the wire, and the bootstrap/reconnect split — against the
engine as it exists *today*, and adds new engine milestones (combat, Brood War) with, at most,
new command-codec entries.

> The staged, milestone-by-milestone version of this slice — with per-milestone tasks, exit
> criteria, and the concrete hurdles each one clears — lives in
> [`implementation/plan.md`](implementation/plan.md).
</content>
