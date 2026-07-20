# 9. Build, modules & layout

## Package layout

The server is a single Gradle project; root package `scboardgame.server`. Packages map one-to-one to
the concerns in this folder:

```
src/main/java/scboardgame/server/
  ServerMain.java     # wires a GameHost + Seats + Javalin app together and starts listening
  host/               # GameHost, the single-writer pipeline, Journal/InMemoryJournal/DurableJournal,
                      #   GameSnapshot, Subscriber, GameStatus, GameHostRegistry            (ch. 2, 6)
  codec/              # IdCodec, OutboundJson, CommandCodec, CatalogJson, RulesetCodec, DecodeError (ch. 3)
  http/               # CommandHandler, ReadHandlers, ViewHandler, BearerAuth, HttpErrorHandling  (ch. 4, 5)
  stream/             # SseChannel — the SSE transport                                         (ch. 5)
  auth/               # Seats, InMemorySeats, CommandActor                                      (ch. 7)
  bootstrap/          # Bootstrap (newGame provisioning) + AdminHandlers                        (ch. 6, 7)
```

**Framework isolation:** only `http/`, `stream/`, `bootstrap/`'s handler classes, and `ServerMain`
import Javalin/Jetty. `host/` and `codec/` are framework-agnostic — the framework choice is reversible
and scoped to those packages. Each package carries a `package-info.java` stating its one
responsibility.

## Toolchain

Java **24**, matching the engine exactly (`java { toolchain { languageVersion =
JavaLanguageVersion.of(24) } }`). A toolchain mismatch breaks the composite build, so this is pinned.
Compilation uses `-Xlint:all`. (Note: the server does *not* rely on `-parameters`; the codec uses
`getRecordComponents()` — ch. 3.)

## Engine linkage — the composite build

The engine is a **sibling repo** (`rulesEngine/`), consumed via a Gradle **composite build** so engine
changes are picked up live during development with no publishing step. Two non-obvious details make
this robust:

1. **The engine declares no `group`/`version`** (its `settings.gradle.kts` sets only
   `rootProject.name`). So it can't be referenced by real Maven coordinates. `settings.gradle.kts` uses
   explicit **dependency substitution**: `build.gradle.kts` depends on the fabricated coordinate
   `implementation("sc-boardgame:engine")`, and the substitution maps it onto the included build's root
   project.
2. **The engine is located by walking up ancestor directories** for a sibling `rulesEngine/` containing
   a `settings.gradle.kts`, rather than a literal `../rulesEngine`. This resolves from both a normal
   sibling checkout *and* a nested git worktree (where `../rulesEngine` would not exist).

**Published-jar fallback** (documented in `settings.gradle.kts`): once the engine stabilizes and starts
publishing, give it a real `group`/`version`, drop the `includeBuild`, and replace the fabricated
coordinate with the real one — no other source change needed.

## Dependencies

Kept lean, honoring the engine's ethos:

- **Jackson** (`jackson-databind`) — inbound/outbound JSON (the engine's hand-rolled catalog JSON is
  one-directional; the server needs real parsing).
- **Javalin** (7.x, on Jetty) — small embedded server with first-class SSE/WebSocket support; fits the
  one-process-per-game model's fast startup better than a heavyweight framework.
- **pcollections** — the engine facade exposes `PVector`/`PSet` in its public signatures but declares
  the dependency as non-transitive `implementation`, so the server declares its own (version-matched).
- **JUnit 5** + **ArchUnit** (the facade-ban test) — test scope.

## Building & running

- `./gradlew build` — compile + run the full test suite.
- `./gradlew run` (`application` plugin, mainClass `scboardgame.server.ServerMain`) — start the server;
  optional port via `--args="<port>"` (default 7070). It prints each seat's bearer token and the admin
  token to stdout at startup.

Requires a Java 24 JDK discoverable by Gradle's toolchain detection (auto-download is off in this
workspace).

See the [quickstart](../quickstart.md) for the end-to-end "spin up and drive a game" walkthrough.
