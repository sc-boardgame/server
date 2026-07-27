# summarization.md — orientation for AI agents working on this project

Read this first. It's the high-signal map for making changes to the **single-game server** without
breaking its load-bearing invariants. For depth, follow the pointers into
[`docs/design/`](docs/design/README.md); for how to run it, see [`docs/quickstart.md`](docs/quickstart.md).

## What this project is (in one paragraph)

A stateful HTTP/SSE server that wraps **one** instance of the pure `rulesEngine` (a sibling repo) and
exposes it to clients: submit commands, observe per-player **redacted** event streams, fetch
bootstrap/reconnect snapshots, and durably journal the game. One OS process = one game. The engine is
the authority on all game logic; **this server transports, it never re-derives game rules.** Phases
S0–S6 are implemented (see [`docs/implementation/plan.md`](docs/implementation/plan.md)).

## Repository map

```
server/
  README.md                      # project status + orientation
  summarization.md               # THIS FILE
  build.gradle.kts               # Java 24, composite build against ../rulesEngine, Jackson+Javalin
  settings.gradle.kts            # engine linkage (upward-dir search + dependencySubstitution)
  docs/
    quickstart.md                # build, run, drive a game over HTTP/SSE
    architecture.md              # original architecture draft (the "why")
    design/                      # AS-BUILT design reference, 10 chapters + index  <-- read for depth
    implementation/plan.md       # staged build order S0–S6
    implementation/phases/*.md   # per-phase spec + an "As implemented" note each (READ THESE)
  src/main/java/scboardgame/server/
    ServerMain.java              # entry point: wires GameHost + Seats + Javalin, starts listening
    host/     # GameHost (single-writer pipeline), Journal/InMemory/Durable, GameSnapshot,
              #   Subscriber, GameStatus, GameHostRegistry
    codec/    # IdCodec, OutboundJson, CommandCodec, CatalogJson, RulesetCodec, DecodeError
    http/     # CommandHandler, ReadHandlers, ViewHandler, BearerAuth, HttpErrorHandling
    stream/   # SseChannel
    auth/     # Seats, InMemorySeats, CommandActor
    bootstrap/# Bootstrap (newGame provisioning), AdminHandlers
  src/test/java/scboardgame/server/...  # mirrors the above; see docs/design/10-testing.md
```

## Build / test / run

- **Build + test:** `./gradlew build` (compiles the engine too, via composite build).
- **Run:** `./gradlew run` (or `./gradlew run --args="<port>"`, default 7070); prints seat + admin tokens.
- **Toolchain:** Java **24** required; Gradle finds it via `org.gradle.java.installations.paths` in
  `~/.gradle/gradle.properties` (auto-download is off). `java` may not be on `PATH`; `gradlew` uses
  `JAVA_HOME` — use `$JAVA_HOME/bin/java` if you need the JVM directly.
- **Single test class:** `./gradlew test --tests '*CodecContractTest' --rerun-tasks`.

## The invariants you MUST NOT break (each has a test that will catch you)

1. **Facade-only engine dependency.** Import engine types only from its public packages (`engine`,
   `engine.command`, `engine.event`, `engine.view`, `engine.state`, `engine.catalog`, `engine.rng`,
   `engine.rules`, `engine.query`). **Never** `engine.reduce..` / `engine.effect..` / any internal.
   `ArchitectureTest` (ArchUnit allow-list) fails the build otherwise.
2. **Single-writer pipeline.** All state mutation goes through `GameHost`'s one `game-host-writer`
   thread; it's the only writer of `current`, the only assigner of the global `seq`, and the only place
   an `Event` becomes a `RedactedEvent`. Reads are lock-free off `current.get()`. Don't add a second
   writer or move reduce off that thread. (`GameHostConcurrencyTest`/`ReadConsistencyTest`.)
3. **Redact before serialize, always.** Only `RedactedEvent`, `PlayerView`, `Rejection`, and the
   catalog ever reach a JSON encoder. **Never serialize a raw `Event` or raw `GameState` to a seat.**
4. **Relay, never re-derive.** Never re-implement legality (`legalCommands` is relayed verbatim),
   redaction (`EventRedactor`/`viewFor` only), or infer state from event diffs.
5. **The codec drift alarm must stay green.** `CodecContractTest` reflects the engine's sealed
   permitted-subtypes and fails if the codec misses one — see below.

## The most common task: the engine grew a Command/Event (drift)

The engine changes often; the composite build picks it up live. After an engine update, a red
**`CodecContractTest`** is *expected signal*, not a mystery — the drift alarm doing its job. To fix:

1. Add each new `Command` variant to the **`CommandCodec` REGISTRY** (the one hand-maintained seam).
2. If a new command/event field uses a **new id type**, teach **`IdCodec`**: inspect its real record
   components — single-component non-sealed → bare scalar; multi-component → object; sealed → object +
   `@kind`. **Don't guess scalar vs composite** (e.g. `UnitId`/`BaseId`/`TransportId`/`ModuleDefId`
   *look* scalar but are composite).
3. New events/rejections usually serialize for free (`OutboundJson` is generic reflection over
   `getRecordComponents()`). Only add code if a new shape genuinely can't be walked.
4. Add a round-trip test for each new command (follow `CommandCodecRoundTripTest`).
5. `./gradlew build` green.

This is exactly how M8 combat (skirmish/support/combat-card commands) was absorbed — one registry +
`IdCodec` extension, no structural change. See
[`docs/design/08-engine-coupling-and-drift.md`](docs/design/08-engine-coupling-and-drift.md).

## Wire format cheat-sheet (`docs/design/03-serialization-codec.md`)

- Envelopes carry `"apiVersion": 1`. Catalog carries `"schemaVersion"` (engine's, currently 34 as
  of engine `3298dac` ("Fix catalog error: Zerg base costs 2 mineral, not 1"); it was 31 at the
  Iteration 5 M10.2–M11.6 catch-up, and 16 pre-Iteration-5).
- Discriminators are **`@`-prefixed**: `@type` for inbound commands, `@kind` for all other sealed
  unions. (Bare `type`/`kind` collide with real components like `PlaceOrder.type`/`GameEnded.kind`.)
- Enums → `name()`. `Optional` → value or `null`. `Map` → array of `{"key","value"}` entries.
- Single-component non-sealed ids → bare scalar; composite/sealed ids → objects.
- **The engine is compiled WITHOUT `-parameters`** → the codec drives off `getRecordComponents()`, not
  Jackson bean/constructor names. Don't "fix" this with `-parameters` (won't help; engine classes are
  already compiled).

## Endpoints (`docs/design/04-http-api.md`)

Control: `POST /api/commands`. Read: `GET /api/legal-commands|status|catalog|meta|health`. Observe:
`GET /api/events` (SSE), `GET /api/view`. Admin: `POST /admin/bootstrap|snapshot`. Auth: seat bearer
token (`Authorization: Bearer`) selects the viewpoint; admin uses `X-Admin-Token`. Status codes: 400
malformed, 401 bad token, 403 impersonation, 422 rule refusal (+`RuleId`).

## Gotchas that have already bitten (don't relearn them)

- **Javalin 7** registers routes via `JavalinConfig.routes` inside `Javalin.create(cfg -> ...)`, NOT
  chained off the instance. SSE handlers commit HTTP 200 *before* the consumer runs, so auth for
  `/api/events` is a `before` filter, not an in-handler check.
- **`Command` has no `player()`** on the interface — extract the actor via the `player` record
  component (`CommandActor.actorOf`).
- **`flow.stack()` index 0 is the active/top frame** (current player); the phase-establishing root
  frame is the *last* element.
- **`Rng` is in `engine.state`**, not `engine.rng`.
- **`(view, watermark)` must be read atomically** — via `GameHost`'s single `AtomicReference<Committed>`
  `current.get()`; splitting them races into a gap on reconnect.
- **SSE reconnect uses subscribe-then-backfill** and filters backfill per-*event* `seq` (a multi-event
  batch can straddle `lastSeen`).
- **Journal is truth, snapshots are cache**; the journal seed is `{players, ruleset, seed}` — never
  bake it into a serialized state.

## Workflow conventions

- Each implementation phase has a spec in `docs/implementation/phases/sN-*.md` with an **"As
  implemented"** note. When you finish work, append/update that note (and the relevant `docs/design/`
  chapter) so the docs track reality — this is a hard project norm.
- Keep `host/` and `codec/` **framework-agnostic** (no Javalin imports); framework code lives in
  `http/`, `stream/`, `bootstrap/` handlers, and `ServerMain`.
- Prefer lean dependencies (match the engine's ethos). Add tests for any non-trivial logic.
- Don't modify the sibling `rulesEngine` from here — read it to learn shapes; it's a separate repo.

## Current status & known follow-ups

S0–S6 implemented, plus the PostgreSQL persistence work (P1–P3, `docs/implementation/persistence/`).
`./gradlew build` is green at **253 tests, 0 failures** (`docs/design/README.md`'s Status section
has the exact breakdown). Combat (engine M8), combat abilities (M9), research/special orders (M10),
and event-card effects (M11) have all been absorbed via the codec — most recently Iteration 5's
one-jump pin-forward from engine `d41ff8f` (M10.1) to `bf6039b` (M11.6 + the `RevealOrder`
re-shape), which grew `CommandCodec.REGISTRY` from 48 to 65 entries and fixed a real `IdCodec` bug
(PCollections-typed inbound fields were reconstructed as plain `ArrayList`/`LinkedHashSet`, which
type-checked then threw at the canonical-constructor call — an HTTP 500, not a 400). See
[`docs/design/08-engine-coupling-and-drift.md`](docs/design/08-engine-coupling-and-drift.md) and
[`docs/design/03-serialization-codec.md`](docs/design/03-serialization-codec.md).

**Update (2026-07-27):** An earlier claim that `rulesEngine`'s `ci/gitea-mirror` was stuck at
`d41ff8f` and would break CI was FALSE — it was measured against the stale GitHub branch, not the
actual Gitea mirror. Verified directly against Gitea: the mirror is up-to-date, the pinned SHA
`e2628c9e36e660edd477ff41578ee5a15f717aea` exists on Gitea, and CI is not broken. See the
correction in `.engine-ref`.

Other open, documented, isolated follow-ups: spectator viewpoint needs an engine public-redaction
addition; `ViewHandler`/`SseChannel` aren't `GameHostRegistry`-aware after `/admin/bootstrap`
hot-replace; the in-memory journal never trims. See each `docs/design/` chapter's "Known limits".
