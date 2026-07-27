# 3. Serialization & the codec

> Package: `scboardgame.server.codec`. Key types: `IdCodec`, `OutboundJson`, `CommandCodec`,
> `CatalogJson`, `RulesetCodec`, `DecodeError`, and the test-side `CodecContractTest`.

The engine ships typed Java values and **no wire format** for them (only the catalog has a JSON
exporter). Defining that JSON boundary is the server's largest net-new subsystem, and it must survive
an engine whose `Command`/`Event` sealed hierarchies grow at nearly every milestone. The design goal:
**new engine variants serialize for free; a new command that the codec can't decode is a build
failure, not a runtime surprise.**

## The two halves

- **Outbound (engine → JSON) is generic.** One reflection-driven serializer walks record components,
  sealed subtypes, enums, collections, `Optional`, and ids. It covers every `RedactedEvent` (116),
  `PlayerView`, and `Rejection` (119) with no per-variant code — the same approach and rationale the
  engine already committed to for its `CatalogExporter`. Persistence P2 gave it a second caller: raw
  `Event`, not just `RedactedEvent` — see "The redaction boundary" below.
- **Inbound (JSON → `Command`) is a strict, hand-kept registry.** Deserialization can't be
  generic-for-free: the codec must pick the right sealed `Command` record for a `@type` and
  reconstruct each field to its typed id/enum. There is exactly **one** file enumerating the 65
  command variants, and a contract test fails the build the moment the engine adds one the registry
  misses. As of engine M11 it also converts two container kinds by raw type ahead of the generic
  `Collection` branch — `org.pcollections` `PVector`/`PSet` — because those types extend
  `java.util.List`/`Set` and so type-check against the generic path without actually constructing
  correctly there; see "PCollections-typed fields" below.

> **Counts drift every engine milestone.** The numbers here (65 commands / 116 redacted events / 119
> rejections) are as of engine **`e16f7ae`**, a post-M11.6 gap-fix catch-up — they grew from 26/54/52
> at S2's original writing, to 40/70/80 when combat (M8) landed during the server's construction
> (absorbed with a 14-line registry extension, see [ch. 8](08-engine-coupling-and-drift.md)), to
> 48/83/94 at M9 (combat abilities), to 48/83/96 at M10.1 (`BuildUnit`'s destroy-cost field), to
> 65/115/118 across M10.2–M11.6 (research/special orders + event-card effects — 17 new command
> variants in one prerequisite pass, see [ch. 8](08-engine-coupling-and-drift.md)), and to 65/116/119
> at `e16f7ae` (`RedactedEvent.WorkerMovedToUnavailablePool` and `Rejection
> .UnitAlreadyMovedThisOrder` — the command count is unchanged, but `PlacePlanet.Attachment`'s
> `existingSide` component was renamed to `existingPlanetPrintedSide` and its meaning changed from a
> compass direction to a printed connector side; the generic reflection-driven codec absorbed the
> rename with no production change, see `CommandCodecRoundTripTest`'s explicit wire-key pin). Always
> trust `getPermittedSubclasses()` (what the contract test asserts), never a hardcoded number.

## Why reflection, verified against `getRecordComponents()`

The engine is compiled **without `-parameters`** (only `-Xlint:all`). So Jackson cannot read the
engine records' *constructor parameter* names, and adding `-parameters` to the *server* build doesn't
help (the engine `.class` files are already compiled). The codec therefore drives off
`Class.getRecordComponents()` — record *component* names are always retained in the class file (the
`Record` attribute) regardless of `-parameters`. This is the single most important implementation
fact in the codec; it is why the outbound serializer walks `getRecordComponents()` directly rather
than relying on bean introspection.

## The wire schema

- **Envelope + version.** Payloads carry `"apiVersion": 1`. The catalog carries its own
  `"schemaVersion"` (engine `CATALOG_SCHEMA_VERSION`, currently 34).
- **Discriminators are `@`-prefixed.** Inbound commands use `@type`; every other sealed union
  (outbound events, rejections, nested unions like `Upgrade`/`ResourceCardId`) uses `@kind`. The `@`
  prefix is deliberate and **collision-proof**: real engine records have components literally named
  `type` (`Command.PlaceOrder`) and `kind` (`RedactedEvent.GameEnded`, `Frame.GameOverFrame`), so a
  bare `"type"`/`"kind"` tag key would be overwritten by the field (dropping the variant tag outbound,
  misreading it inbound). `@` is not a legal Java identifier, so it can never collide with a component.
- **Enums** serialize as `name()` strings (`Faction`, `OrderType`, `Side`, `RuleId`, …).
- **`Optional`** serializes as its value, or JSON `null` when empty (present-but-null, never omitted —
  keeps object shape stable and round-trips).
- **`Map`** serializes as an **array of `{"key":…,"value":…}` entries** (uniformly), because a
  composite-id map key can't be a JSON object key.

## Id encoding (`IdCodec`) — applied identically inbound and outbound

Matching the catalog dump's convention so the catalog and the live feed agree:

- **Single-component, non-sealed ids → bare scalar:** `PlayerId(String)` → `"player1"`, `CardId(int)`
  → `47`, plus `PlanetId`, `RouteId`, `EventCardId`, `UnitDefId(String)`, `BuildingDefId`.
- **Composite ids → object:** `OrderId(PlayerId owner, OrderType type, boolean special, int index)`,
  `RouteEndpoint(PlanetId planet, Side side)`, `UnitId(UnitDefId, int)`, `BaseId(PlayerId, int)`,
  `TransportId(PlayerId, int)`, `ModuleDefId(Race, ModuleType)`. (The last four *look* scalar but are
  verified composite in `engine.state`/`engine.catalog` — an early-draft misclassification.)
- **Sealed id → object with `@kind`:** `ResourceCardId` =
  `AreaResourceCardId(PlanetId, int)` | `PermanentResourceId(PlayerId, int)`.

`IdCodec.decode(Type, JsonNode)` is also the strict generic reconstructor every inbound field flows
through (recursing into nested payload records like `Attachment` and the sealed `Upgrade`).

### PCollections-typed fields (engine M11)

Every inbound `Collection`-typed field up to engine M10.1 was a plain `java.util.List`/`Set`. Engine
M11 introduces the first inbound fields typed as `org.pcollections.PVector`/`PSet`
(`Command.PlayEventCard.cards`, `Command.UseSpecializedStrategy.cards`, `EventCardResolution.
GainTransportsChoice.routes`, `EventCardResolution.DepleteAreasChoice.areas`, `EventCardResolution.
RelocateUnitsChoice.units`). Because `PVector extends List` and `PSet extends Set`, the generic
`Collection` branch in `IdCodec.decodeParameterized` type-checks against them — and then fails at the
canonical-constructor call (`IllegalArgumentException: argument type mismatch`, an HTTP **500**, not
the 400 a malformed request should produce), because a plain `ArrayList`/`LinkedHashSet` isn't
assignable to a `PVector`/`PSet`-typed constructor parameter. The fix converts by raw type
(`TreePVector.from(items)` / `HashTreePSet.from(items)`) before the plain-`java.util` fallback.

### Nested unions two levels deep (engine M11)

`EventCardResolution` (13 permitted record subtypes, tagged `@kind` like any other nested sealed
union) needs no special-case code: `IdCodec.decodeSealed` already drives off
`getPermittedSubclasses()`. Two shapes are worth calling out because they are the ones most likely
to break a hand-written decoder rather than the generic one:
- **`GainConquestPointChoice()`** — a zero-component record. `decodeRecordObject`'s allowed-field set
  is just the discriminator, and the constructor-args array is empty; nothing here assumes at least
  one component.
- **`PurchaseBuildingOrModuleChoice`** nests `Command.PurchaseBuildingOrModule.Upgrade` — the same
  sealed `Upgrade` union already reconstructed inside `Command.PurchaseBuildingOrModule` itself, now
  appearing a second place, one level further from the top-level `@type` envelope. It decodes
  identically both times; `IdCodec` has no notion of "how deep" it is recursing.

## The classes

- **`IdCodec`** — `encode(Object) → JsonNode`, `decode(Type, JsonNode) → Object`. Ship-first; everything
  else depends on it.
- **`OutboundJson`** — `API_VERSION = 1`, `KIND_KEY = "@kind"`, `mapper()`, `encode(Object) → JsonNode`,
  and the envelopes `eventEnvelope(long seq, RedactedEvent)` (`{apiVersion, seq, event}`),
  `viewEnvelope(PlayerView)` / `viewEnvelope(long seq, PlayerView)` (`{apiVersion[, seq], view}`),
  `rejectionEnvelope(Rejection)` (`{apiVersion, rejection}`), and `bootstrapRequiredEnvelope(long)`.
- **`CommandCodec`** — `TYPE_KEY = "@type"`; a hand-maintained 65-entry `REGISTRY`;
  `decode(String|JsonNode) → Command` (strict), `encode(Command) → ObjectNode` /
  `encodeToString(Command)` (symmetric, used by round-trip tests and `GET /legal-commands`),
  `registeredTypes()`.
- **`CatalogJson`** — `SCHEMA_VERSION` and `toJson(Catalog)`, a straight passthrough to the engine's
  `CatalogExporter.toJson`. The catalog shape is never re-implemented.
- **`RulesetCodec`** — a small hand-written codec for `Ruleset`, because the generic decoder can't
  rebuild its `PSet<Variant>` component from a plain set. Used by the durable journal header (ch. 6)
  and by `/admin/bootstrap` request parsing (ch. 7).
- **`DecodeError extends RuntimeException`** — the typed well-formedness failure. `POST /api/commands`
  maps it to HTTP 400 (ch. 4).

## Strictness (inbound)

`CommandCodec.decode` throws `DecodeError` — never a partial or guessed `Command` — on any of:
malformed JSON, a missing/blank `@type`, an unknown `@type`, a missing field, an extra field, a
wrong scalar type, or an unparseable id. The codec guarantees **well-formedness only**; legality is
the engine's job. A well-formed but illegal command flows to `reduce` and comes back as a typed
`Rejection` (HTTP 422), which is correct — the engine is the authority on legality.

## The drift alarm (`CodecContractTest`)

The engine-drift guard, mirroring the engine's own registry/golden-file discipline:

- reflect `Command.getPermittedSubclasses()` → assert `CommandCodec.registeredTypes()` covers every
  one; a gap fails the build naming the uncovered variant (`missing a registry entry for: [MoveUnit]`);
- reflect `RedactedEvent`/`Rejection` permitted subtypes → assert `OutboundJson` can serialize every
  one (a recursive shape check that also catches a new event carrying an id `IdCodec` doesn't know);
- reflect **raw `Event`'s** permitted subtypes and assert the same recursive shape check passes on
  every one (persistence P2 task 1) — see "The redaction boundary" below for why raw `Event`
  entered the codec's coverage at all;
- assert `PlayerView`'s whole embedded state graph is serializable by the generic pass.

A permanent `theAlarmBitesWhenAVariantIsDropped` test locks the `Command`/`RedactedEvent`/`Rejection`
coverage logic in; the raw-`Event` arm has its own bite-proof
(`theRawEventAlarmBitesWhenAVariantCarriesAnUnserializableShape`), fed a local record with an
unserializable shape rather than a dropped variant, since the shape-walk (unlike the registry
compare) can't be bitten by simply removing something from a set. **This is what makes engine M8
combat (new commands/events) a compile/test failure in one file rather than a silent runtime gap.**
The measured counts are asserted at runtime: `Command` = 65, `RedactedEvent` = 116, `Rejection` = 119
(as of engine `e16f7ae`; up from 40/70/80 at engine M8, 48/83/94 at engine M9, 48/83/96 at engine
M10.1, 65/115/118 at M11.6); raw `Event` = **116**, shipped *before* `PostgresJournal` ever encoded
one, and found no gap on its first run (identical to `RedactedEvent`'s count today — an observation
about the current engine, not a structural guarantee, so the two arms are asserted independently
rather than one being derived from
the other).

## The redaction boundary

The only domain values `OutboundJson` is ever handed **on a path a seat can read** are `RedactedEvent`
(from the fan-out, ch. 2), `PlayerView` (from `viewFor`), `Rejection`, and the catalog. The redacted
forms already blank/omit hidden info and `Rng` by construction, so serializing them is safe.
`PlayerView` embeds a full `GameState`, so `viewEnvelope` walks the entire state graph — but it is the
*redacted* view (hands as counts, `Rng` blanked, orders as `RedactedOrder`), never a raw `GameState`.
There is no code path that serializes a raw `Event` or raw `GameState` **to a seat**.

**`OutboundJson.encode` gained a second caller in persistence P2, and it is handed a raw `Event`.**
`PostgresJournal.append` calls `OutboundJson.encode(event)` for every event in a committed batch and
writes the result into `game_event.event` — the archive is deliberately un-redacted
(persistence/plan.md §6 decision 7: "events are stored raw; redaction is per-viewer and happens on
the way out"). This does not weaken the guarantee above: `game_event` is write-only from this
server's own code (no `SELECT ... FROM game_event` appears anywhere outside test-only introspection —
verified by grep), and nothing that reads it back exists in this codebase. The redaction boundary
therefore reads precisely as: *redaction gates everything a player can observe; the archive is a
separate, deliberately un-redacted permanent record that this server writes but never reads back*
(ch. 6 has the full schema and hierarchy). The drift alarm above covers this caller too, so a future
`Event` variant `OutboundJson` can't encode fails the build here, not mid-game inside
`PostgresJournal.append`.

**A third un-redacted caller arrived with bug reporting (ch. 4).** `bugreport.ReportContext` hands
`OutboundJson.encode` both a raw `GameState` (from `GameHost.currentState()`, the accessor whose own
Javadoc says it sits outside the redaction boundary) and every raw `Event` off the journal, and
`IssueAssembler` puts the result into a GitHub issue. This is the same category as the archive above,
not a hole in the guarantee: the destination is a maintainer's tracker chosen by whoever set
`SC_BUGREPORT_GITHUB_REPO`, never a seat, and no `/api` response carries any of it. It is a
*deliberate* inversion — a report limited to the reporter's own redacted slice usually cannot
diagnose the bug it is about, since that slice is the half already known to be wrong — and the
assembled issue opens with a warning saying so in as many words. Unlike the archive, this caller must
never fail the request, so it catches `OutboundJson`'s drift alarm and records the failure *in the
issue* rather than turning the one report about a novel engine shape into a 500.
