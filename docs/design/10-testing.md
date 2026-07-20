# 10. Testing

The server mirrors the engine's layered, evidence-driven testing ethos: each load-bearing decision has
a test that would fail loudly if it broke. Tests are grouped by the concern they defend.

## Architecture / drift guards

- **`ArchitectureTest`** (ArchUnit) — the facade ban (ch. 8), an allow-list of engine public packages.
  Proven to bite on an illegal `engine.reduce..` import.
- **`CodecContractTest`** — the drift alarm (ch. 3, 8). Reflects `getPermittedSubclasses()` over
  `Command`/`RedactedEvent`/`Rejection` and asserts the codec covers every variant; a permanent
  `theAlarmBitesWhenAVariantIsDropped` test locks the coverage logic. This is the test that fired when
  engine M8 combat landed.
- **`EngineLinkageSmokeTest`** — constructs `EngineImpl(CatalogFixtures.m1Stub())`, proving the engine
  resolves on the classpath.

## Codec round-trips

- **`CommandCodecRoundTripTest`** — `Command → JSON → Command` equals the original for every variant,
  including the composite-id and payload-heavy ones (`MoveUnit`, `TransportUnit`, `PlaceZAxisRoute`,
  `PurchaseBuildingOrModule` with its payment map, and the combat commands).
- **`IdCodecTest`** — per-id-type round-trips, especially the composite ids (`OrderId`, `RouteEndpoint`,
  both `ResourceCardId` variants) and any combat id shapes.
- **`OutboundStabilityTest`** — serializes real `RedactedEvent`s harvested by driving a game, plus a
  `PlayerView` and representative `Rejection`s; asserts schema-valid, `@kind`-tagged JSON with `RuleId`
  present on rejections.
- Strictness cases — malformed / unknown-`@type` / missing / extra / wrong-scalar / unparseable-id →
  `DecodeError`, never a partial command.
- **`CatalogJsonTest`** — the catalog output parses and carries `schemaVersion`.

## Pipeline & concurrency (`host/`)

- **`GameHostWalkingSkeletonTest`** — drives `newGame` → Setup → a full no-combat round entirely through
  `submit`, picking each command from `legalCommands`; asserts the engine's accept/offer invariant and
  that the flow ends where expected. (A `GameDriver` test helper encapsulates the generic drive loop.)
- **`GameHostConcurrencyTest`** — N threads submit concurrently; asserts the journal's seqs form one
  gap-free total order, no event lost/duplicated, and folding the journal reproduces `current`.
- **`GameHostReadConsistencyTest`** — interleaves reads with concurrent writes; asserts a read never
  observes a torn/partial state.
- **`GameHostRefusalTest`** — an illegal command returns the typed `Rejection` and leaves `current`,
  `nextSeq`, and the journal untouched.
- **`GameHostViewWatermarkTest`** — hammers reads vs. writes and asserts the returned `(view,
  watermark)` always equals folding the journal to exactly the returned watermark (the atomic-read
  invariant, ch. 2), plus per-seat hand redaction.
- **`BootstrapTest`**, **`InMemoryJournalTest`** — the provisioning seam and the journal contract.

## HTTP, observe & reconnect

- **`HttpServerTest`** — the headline end-to-end drive: with two seat tokens, over HTTP only
  (`java.net.http.HttpClient`), create a game and drive it from `newGame` through Setup and a full round
  via `GET /api/legal-commands` + `POST /api/commands`. Plus authz (403/401), malformed (400), refusal
  (422 + `RuleId`), and the read endpoints.
- **`CommandActorTest`** — `actorOf` extracts the right player from a command's `player` component.
- **`SseChannelTest`** — divergence (two seats, genuinely owner-only content), ordering (each event once
  in `seq` order), no-leak, and slow-consumer drop (the healthy subscriber keeps receiving while the
  slow one is dropped, without stalling the writer).
- **`ViewHandlerTest`** — `GET /api/view` over real HTTP: 401s, watermark consistency, per-seat divergent
  redaction.
- **`SseReconnectTest`** — exact `Last-Event-ID` catch-up (including a command racing the reconnect
  handshake), and the past-window re-bootstrap → `GET /api/view` → resume-from-watermark round trip.

## Durability

- **`DurableJournalTest`** — the durability proof: fold a recorded journal from `newGame` through
  `reduce` and assert it reproduces `current`; restart recovery (rebuild a `GameHost` from the file,
  assert equal state + resumed seq); and the journal-tail-wins property (a deliberately stale snapshot
  still yields the fully-current state).
- **`AdminHandlersTest`** — `POST /admin/bootstrap` provisions a fresh game (returns seats) that the
  command flow accepts; the admin gate rejects a missing/wrong `X-Admin-Token`; `POST /admin/snapshot`
  works.

## Running the suite

`./gradlew build` runs everything. Concurrency- and timing-sensitive tests (the `GameHost*`, SSE, and
durability suites) were each re-run several times during development to rule out flakiness. HTTP/SSE
tests bind an ephemeral port (`start(0, …)`) and use the JDK `HttpClient`, so no external services are
needed.

## What is deliberately *not* tested here

Game-rule correctness — that is the engine's job, covered exhaustively by its own suite. The server's
tests assert *transport* correctness: ordering, redaction pass-through, wire round-trips, resumption,
and durability. Where a test needs to know "what is public," it reuses the engine's own
`EventRedactorTest`/`PlayerViewTest` expectations rather than re-deriving them.
