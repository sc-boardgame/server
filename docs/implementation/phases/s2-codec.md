# S2 — The serialization boundary (codec) + the drift alarm

> Phase 2 of the [server implementation plan](../plan.md). **Critical path.** Depends on S1.
> The largest net-new subsystem ([plan Hurdle 1/2](../plan.md#3-hurdles-and-which-milestone-clears-each)).

## Goal

Define the JSON ⇄ engine-type mapping and the contract test that keeps it honest as the engine
grows. The engine ships **no wire format** for commands/events/views (only the catalog has an
exporter). This phase builds:

- **outbound** (engine → JSON): reflection-driven, covering `RedactedEvent`, `PlayerView`,
  `Rejection` — every variant, by construction;
- **catalog** (engine → JSON): a passthrough to `CatalogExporter.toJson`;
- **inbound** (JSON → `Command`): a strict registry over the **26** command variants;
- **the sealed-subtype contract test**: a build-failing drift alarm.

## Depends on / unblocks

- **Depends on:** S1 (there is a pipeline whose inputs/outputs need encoding).
- **Unblocks:** S3 (endpoints wrap the codec), S4 (SSE serializes `RedactedEvent`).

## Engine surface touched (verified — the shapes you encode)

**Outbound targets** (the server serializes these, **never** raw `Event`/`GameState`):
- `engine.view.RedactedEvent` — a sealed interface with **54 variants** (mirrors `Event`
  one-for-one). Produced by `EventRedactor.redact`. The redacted forms already blank/omit hidden
  info and `Rng`, so serializing them is safe by construction.
- `engine.view.PlayerView` — the bootstrap/reconnect snapshot. Its `orderStacks` expose
  `RedactedOrder(PlayerId owner)` only; its `Rng` is blanked to `Rng.seeded(0)`; hidden hands are
  counts. Serialize as-is.
- `engine.command.Rejection` — sealed, **52 variants**, every one ending in a `RuleId rule` field
  (plus typed context fields). The `RuleId` serializes as its `name()`.
- `engine.catalog.Catalog` — do **not** re-serialize; call `CatalogExporter.toJson(catalog)`.

**Inbound targets** — `engine.command.Command`, sealed, **26** top-level variants. Representative
shapes (verified) showing the encoding challenges:

```java
record ChooseFaction(PlayerId player, Faction faction)                       // enum field
record PlaceOrder(PlayerId player, OrderType type, PlanetId planet)          // enum + id
record RevealOrder(PlayerId player, OrderId order)                           // composite id
record MoveUnit(PlayerId player, OrderId order, UnitId unit, int destAreaIndex)
record TransportUnit(PlayerId player, OrderId order, UnitId unit, RouteId route, int destAreaIndex)
record DiscardCombatCards(PlayerId player, Set<CardId> cards)                // set of ids
record PlacePlanet(PlayerId player, PlanetId planet, Optional<Attachment> attachment)  // Optional + nested record
record PlaceZAxisRoute(PlayerId player, RouteEndpoint majorEnd, RouteEndpoint minorEnd) // composite values
record PlaceStartingForces(PlayerId player, List<Integer> unitAreaIndexes, RouteId transportRoute) // list + optional-ish id
record PurchaseBuildingOrModule(PlayerId player, OrderId order, Upgrade upgrade, Map<ResourceCardId, Integer> payment)
// nested payloads (NOT Commands, but the codec must construct them):
//   Attachment(PlanetId existingPlanet, Side existingSide, Side newPlanetPrintedSide)
//   sealed Upgrade = Building(BuildingDefId id) | Module(ModuleDefId id)   // needs its own kind discriminator
//   payment maps a composite id (ResourceCardId) as a JSON key → must serialize as an array of entries, not an object
```

**Id shapes the codec must round-trip** ([plan Hurdle 2](../plan.md#3-hurdles-and-which-milestone-clears-each)):
- *Single-component (scalar-unwrap):* `PlayerId(String)`, `PlanetId`, `CardId(int)`, `RouteId`,
  `EventCardId`, `UnitDefId(String)`, `BuildingDefId` → encode as the bare scalar (matches the
  catalog dump's convention).
- *Composite (structured object):* `OrderId(PlayerId owner, OrderType type, boolean special, int index)`,
  `RouteEndpoint(PlanetId planet, Side side)`, **`UnitId(UnitDefId, int)`**, **`BaseId(PlayerId, int)`**,
  **`TransportId(PlayerId, int)`**, **`ModuleDefId(Race, ModuleType)`** (these four were misclassified
  as scalar in an earlier draft — verified composite against `engine.state`/`engine.catalog` at S2),
  and the sealed `ResourceCardId`
  (`AreaResourceCardId(PlanetId planet, int areaIndex)` | `PermanentResourceId(PlayerId owner, int index)`)
  → encode as objects (the sealed one with a `@kind` discriminator). These **cannot** flatten to one
  string.
- *Enums:* `Faction`, `OrderType`, `Side`, `BuildStep`, `SetupStep`, `Race`, `Variant`, `RuleId` →
  `name()` strings.

## Tasks

1. **`codec/IdCodec.java`** — the id encoding/decoding, applied identically inbound and outbound and
   matching `CatalogExporter`'s convention so the catalog dump and live feed agree. One method per
   id type is fine, or a small reflective helper: single-component record → scalar; multi-component
   record → object; sealed id → object with `kind`. **Ship this first** — every other codec piece
   depends on it.
2. **`codec/OutboundJson.java`** — generic, reflection-driven serialization over record components /
   sealed subtypes / enums / `List`/`Set`/`Map` / `Optional`, following
   [architecture §4.1](../../architecture.md#41-outbound-engine--client-reflection-driven-following-catalogexporter)
   and `CatalogExporter`'s rules: record → object (components in declaration order); sealed → its
   concrete record tagged `{"kind": "<SimpleName>", ...}`; enum → `name()`; `Map` → array of
   entries; ids via `IdCodec`. With Jackson, register a polymorphic type resolver keyed on the
   sealed subtype's simple name. Covers `RedactedEvent` (all 54), `PlayerView`, `Rejection` (all 52)
   with no per-variant code. Wrap each payload in a small envelope carrying `apiVersion` and, for
   events, the `seq`.
3. **`codec/CatalogJson.java`** — trivial: `CatalogExporter.toJson(catalog)` passthrough, tagged with
   `CATALOG_SCHEMA_VERSION` (already in the exporter output). Never re-implement the catalog shape.
4. **`codec/CommandCodec.java`** — the **one** place enumerating command variants
   ([architecture §4.2](../../architecture.md#42-inbound-client--engine-a-small-command-codec-registry)).
   Inbound: read a `{"type": "<SimpleName>", ...fields}` envelope, dispatch to the right `Command`
   record, reconstruct each field (ids via `IdCodec`, enums by `name()`, nested payloads like
   `Attachment` recursively). **Strict:** unknown `type`, missing/extra field, or an id that can't be
   parsed → throw a typed `DecodeError` (S3 maps it to HTTP 400). Never guess or partially construct.
   Well-formedness only — legality is the engine's job (a well-formed but illegal command flows to
   `reduce` and returns a `Rejection`).
5. **`codec/CodecContractTest`** (test — the drift alarm,
   [architecture §4.3](../../architecture.md#43-a-contract-test-guarding-drift)):
   - `Command.class.getPermittedSubclasses()` → assert `CommandCodec` decodes every one.
   - `RedactedEvent.class.getPermittedSubclasses()` and `Rejection.class.getPermittedSubclasses()` →
     assert `OutboundJson` serializes every one (walking a constructed instance of each, or at least
     asserting the resolver knows the subtype).
   - A missing entry fails the build with a message naming the uncovered variant. This is what makes
     engine M8 combat (new commands/events) a *compile/test* failure in one file, not a runtime gap.

## Tests to write

- **Command round-trip** per variant: `Command → JSON → Command` equals the original, for all 26.
  Include the composite-id ones explicitly (`RevealOrder`/`MoveUnit`/`PlaceZAxisRoute`).
- **Id round-trip** per id type (task 1), especially `OrderId`, `RouteEndpoint`, `ResourceCardId`
  (both sealed variants).
- **Outbound stability:** serialize a representative `RedactedEvent` of several kinds, a `PlayerView`,
  and each `Rejection` family; assert schema-valid, `kind`/`type`-tagged JSON with `RuleId` present
  on rejections.
- **Strictness:** malformed/unknown command JSON → `DecodeError`, never a partial `Command`.
- **The contract test** (task 5): passes on the current surface; **prove it bites** by temporarily
  removing one variant from `CommandCodec` and confirming the test fails.
- **Catalog:** `CatalogJson` output parses and carries `schemaVersion` == `CATALOG_SCHEMA_VERSION`.

## Exit checklist

- [ ] Every 26 `Command` variant round-trips through JSON unchanged.
- [ ] Every composite id (`OrderId`, `RouteEndpoint`, `ResourceCardId`) round-trips.
- [ ] Every `RedactedEvent`/`PlayerView`/`Rejection` serializes to stable, `kind`-tagged JSON.
- [ ] `CodecContractTest` passes now and provably fails when a permitted subtype is dropped.
- [ ] Catalog is served via `CatalogExporter.toJson`, never re-implemented.
- [ ] Inbound is strict: malformed input is a decode error, never a guessed `Command`.

## Notes / gotchas

- **Re-verify the counts before coding** — run `getPermittedSubclasses()` yourself; the 54/~52/~24
  figures are as of engine M8.1 and drift every milestone.
- The nested payload records (`Attachment`, the `PurchaseBuildingOrModule` target, `PlaceStartingForces`'s
  roster, `CardPayment` on build events) are ordinary records — reflection handles them; just make
  sure `IdCodec` is consulted for any id-typed component inside them.
- Pick the discriminator key once: inbound commands use `@type`, every other sealed union uses
  `@kind`. **The keys are `@`-prefixed** (not bare `"type"`/`"kind"` as architecture §4.4 originally
  said): real engine components are named `type` (`Command.PlaceOrder`) and `kind` (`GameEnded`,
  `Frame.GameOverFrame`), so a bare tag key collides — silently dropped outbound, misread inbound. The
  `@` prefix isn't a legal Java identifier, so it's collision-proof. (architecture §4.4 has been
  corrected to match.)
- **The engine is compiled WITHOUT `-parameters`** (only `-Xlint:all`) — the earlier "(the engine
  already does)" was wrong. Jackson therefore can't read engine records' constructor parameter names,
  and adding `-parameters` to the *server* build doesn't help (engine `.class` files are already
  compiled). Drive the codec off `Class.getRecordComponents()` — record *component* names are always
  retained in the class file regardless of `-parameters`, which is what the S2 codec does.

---

## As implemented (S2 — done)

Shipped in commit "S2: serialization boundary (codec) + sealed-subtype drift alarm".
`./gradlew build` green; 36 tests (26 new). Facade ban intact (codec imports only allowed engine
roots + Jackson + java + pcollections).

- **Verified permitted-subtype counts** (measured via `getPermittedSubclasses()`, asserted by
  `CodecContractTest`): `Command` = **26**, `RedactedEvent` = **54**, `Rejection` = **52** *at the time
  S2 shipped*. **Update:** engine **M8 combat** later completed and grew these to **40 / 70 / 80**; the
  drift alarm flagged the 14 new battle commands and the registry absorbed them with no structural
  change (no new id shapes; one new `CombatCardSlot` enum, serialized generically). See
  [`../../design/08-engine-coupling-and-drift.md`](../../design/08-engine-coupling-and-drift.md).
- **Classes** (all `scboardgame.server.codec`):
  - `IdCodec` — `encode(Object) → JsonNode`, `decode(Type, JsonNode) → Object` (the strict generic
    JSON→value reconstructor every inbound field flows through). Single-component non-sealed id →
    bare scalar; composite id → object; sealed `ResourceCardId` → object + `@kind`.
  - `OutboundJson` — `API_VERSION = 1`, `KIND_KEY = "@kind"`, `mapper()`, `encode(Object) → JsonNode`,
    and envelopes `eventEnvelope(seq, RedactedEvent)`, `viewEnvelope(PlayerView)`,
    `rejectionEnvelope(Rejection)`. Generic reflection over `getRecordComponents()`.
  - `CommandCodec` — `TYPE_KEY = "@type"`, `registeredTypes()`, `decode(String|JsonNode) → Command`,
    `encode(Command) → ObjectNode` / `encodeToString`. Hand-maintained 26-entry `REGISTRY` is the one
    variant-enumerating seam.
  - `CatalogJson` — `SCHEMA_VERSION` (= 16), `toJson(Catalog)` passthrough.
  - `DecodeError extends RuntimeException` — well-formedness failure (S3 → HTTP 400).
- **Wire shape:** discriminators `@type` (inbound commands) / `@kind` (all other sealed unions,
  incl. nested `Upgrade`/`ResourceCardId`); `Map` → array of `{"key":…,"value":…}` entries;
  `Optional` empty → JSON `null` (present-but-null, never omitted); envelopes carry `apiVersion:1`,
  events also `seq`; commands serialize bare (no envelope) for round-trips / `legal-commands`.
- **Drift alarm bites:** dropping a registry entry fails `CodecContractTest` naming the variant
  (`missing a registry entry for: [MoveUnit]`); a permanent `theAlarmBitesWhenAVariantIsDropped`
  test locks the behavior in. The event/rejection side is a recursive shape-checker that fails
  naming the path if a variant carries a type the reflective serializer can't walk (catches a new
  event with an unknown composite id).
- **Note for S3/S4:** `PlayerView` embeds a full `GameState`, so `viewEnvelope` walks the entire
  state graph — all records/enums/sealed/collections, covered by the generic pass and exercised by a
  real harvested `PlayerView`. Keep serving `PlayerView` (never raw `GameState`) — the redaction
  boundary holds because the redacted forms already blank hidden info.
