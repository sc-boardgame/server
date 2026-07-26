# 8. Engine coupling & drift

The engine keeps changing — new commands, events, frames, whole subsystems land at nearly every
milestone. The server survives that **by construction**, through five mechanisms. This chapter is the
one to read to understand why an engine milestone touches, at most, one file here.

## 1. Facade-only dependency (enforced by a build-failing test)

The server depends on the engine **only** through its public facade (`engine.Engine`, `EngineImpl`,
`ReduceResult`) and the public sealed value types (`Command`, `Event`, `Rejection`, `PlayerView`,
`RedactedEvent`, `EventRedactor`, `Catalog`, `CatalogExporter`, and the public `engine.state`/
`engine.catalog`/`engine.query`/`engine.rules` types they traffic in). It **never** imports
`engine.reduce..`, `engine.reduce.decider..`, `engine.reduce.applier..`, `engine.effect..`, or any
other internal.

This is enforced by `ArchitectureTest` (ArchUnit), written as an **allow-list**, not a deny-list — a
new engine internal package is banned by default. The allowed roots are `engine`, `engine.command`,
`engine.event`, `engine.view`, `engine.state`, `engine.catalog`, `engine.rng`, `engine.rules`,
`engine.query`, plus `org.pcollections..` (the engine facade exposes `PVector`/`PSet`),
`com.fasterxml.jackson..`, `io.javalin..`/`org.eclipse.jetty..`, and `java..`. The ban is proven to
bite: an illegal `import engine.reduce.decider.Decider` fails the test.

New engine *internals* are invisible to the server. Almost every breaking engine refactor localizes to
one file (the codec) with a clear message.

## 2. Reflection-driven outbound serialization

New `Event`/`RedactedEvent`/`Rejection` variants serialize with **zero server changes** — the outbound
serializer walks `getRecordComponents()` generically (ch. 3). A new event just serializes.

## 3. One command-codec seam + the drift alarm

Inbound is the one place that isn't generic-for-free: each `Command` variant needs a registry entry.
`CommandCodec` is that single seam, and `CodecContractTest` reflects `getPermittedSubclasses()` and
**fails the build** if the codec misses any current variant. So a new engine command is a
*compile/test* failure in one known file, naming the uncovered variant — never a silent runtime gap.

## 4. `legalCommands` as the UI/validation contract

The server never re-derives legality; it relays `Engine.legalCommands` verbatim. When the engine's
rules change, the server's behavior follows for free.

## 5. Events as the observe contract

The server never recomputes game logic from state diffs; it forwards redacted events. New game facts
show up as new redacted events automatically.

## The drift alarm in action (M8 combat)

This is not hypothetical. During the server's own construction, the engine advanced from **M8.1
(combat data only)** to **M8 complete** — real combat landed with a batch of new battle commands
(skirmish pairing, support assignment, combat-card placement, retreat, resolution) and their events.
The composite build picked the new engine sources up live, and `CodecContractTest` **fired exactly as
designed**, naming the newly-uncovered command variants. The fix was the localized change the whole S2
architecture promised: add the new variants to the one registry, teach `IdCodec` any new combat id
shapes, and the generic outbound path serialized the new events for free. No structural change
anywhere else in the server. See the S2 phase doc's "As implemented" note for the specifics of what
combat added.

> **Operational note:** because the linkage is a live composite build against the engine working tree,
> a `./gradlew clean build` after the engine advances is what surfaces drift. Treat a red
> `CodecContractTest` after an engine update as *expected signal* — the alarm doing its job — and
> extend the codec, rather than as a mystery regression.

## The drift alarm in action, again (M10.2–M11.6 research/special orders + event cards)

The pin-forward prerequisite that moved the server from engine M10.1 to M11.6 in one jump repeated
the same pattern at a larger scale: 17 new `Command` variants (4 research/special-order, 13
event-card-effect) fired the exact same "missing a registry entry for: […]" failure, closed the exact
same way — 17 new registry lines under two new headings (`CommandCodec` §M10.2/M10.4,
§M11.1–M11.6). But this pass also surfaced a variation on mechanism 3 the M8 pass didn't: **M11 is
the first milestone to declare inbound fields typed as `org.pcollections.PVector`/`PSet`**
(`Command.PlayEventCard.cards`, `Command.UseSpecializedStrategy.cards`, three fields on
`EventCardResolution` variants). Because those types extend `java.util.List`/`Set`, the generic
`Collection` branch in `IdCodec.decodeParameterized` *type-checked* against them and only failed at
the canonical-constructor call — an `IllegalArgumentException` surfacing as an HTTP **500**, not the
400 a malformed request should produce, and not caught by the registry-coverage half of the drift
alarm at all (it is a construction-time failure, not a missing-variant one). The fix was still a
localized one — two `isAssignableFrom` checks in `IdCodec`, ahead of the plain-`java.util` fallback —
but it is a reminder that "the registry has an entry for it" and "the codec actually constructs it"
are two different guarantees; see [ch. 3](03-serialization-codec.md)'s "PCollections-typed fields"
section for the fix, and `CommandCodecRoundTripTest` for the round-trip coverage that would have
caught this at test time (it did, once written) rather than at request time.

## Verified engine facts (and corrections found during implementation)

The plan's engine-baseline table was written against a snapshot; implementation verified the surface
against the sources and corrected several entries (all recorded in the phase docs' "As implemented"
notes):

- **`Rng` lives in `engine.state`**, not `engine.rng` (which holds the `Prng` utility).
- **The engine is compiled without `-parameters`** — the codec must drive off `getRecordComponents()`,
  not Jackson constructor-parameter names (ch. 3).
- **`UnitId`, `BaseId`, `TransportId`, `ModuleDefId` are composite ids** (objects), not scalars.
- **`flow.stack()` index 0 is the active/top frame** (→ current player); the phase-establishing root
  frame is the *last* element (ch. 2).
- **`Command` has no interface-level `player()` accessor** — extract the actor by reflecting the
  `player` record component (ch. 7).
- **Bare `type`/`kind` discriminators collide** with real components (`PlaceOrder.type`,
  `GameEnded.kind`); the wire uses `@type`/`@kind` (ch. 3).
- **`Ruleset`'s `PSet<Variant>`** can't be rebuilt by the generic decoder — hence the hand-written
  `RulesetCodec` (ch. 3).

## Net effect

A routine engine milestone touches, at most, the command codec (one file) and possibly the bootstrap
config. Everything else — pipeline, streaming, redaction pass-through, catalog serving — is inert to
engine churn.
