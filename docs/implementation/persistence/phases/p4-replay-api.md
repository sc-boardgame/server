# P4 — Replay read API + drift harness

> Phase 4 of the [persistence plan](../plan.md). Depends on P2 and P3.
> The payoff phase: this is where a saved game becomes something you can actually watch.

## Goal

Expose the archive: list finished games, fetch a game's metadata and command log, and stream its
recorded events in the **exact envelope the live SSE feed already uses**, so a replay viewer is the
existing client fed from a file instead of a socket.

Then build the thing the archive makes possible and nothing else does: a **drift harness** that
re-folds an archived game under the current engine and diffs the re-derived events against the
recorded ones — a golden-replay regression suite over every real game ever played.

## Depends on / unblocks

- **Depends on:** P2 (`EventArchive`, stored events), P3 (`status = 'COMPLETED'`, which the scope
  check keys on).
- **Unblocks:** a replay UI (not in scope here — this phase delivers the API it would consume).

## Engine surface touched

`Engine.reduce` and `GameState.newGame`, in the drift harness only (task 5), via `JournalFold`.
The serving path touches **no engine code at all** — that is the point.

---

## Scope decision, restated

**Replay serves completed games and is full-information.** Live observation stays the redacted path
(`GET /api/view` + SSE), unchanged.

Why: redacting a stored event requires a typed `Event`, and there is no inbound event decoder —
`OutboundJson` is encode-only ([plan.md hurdle 5](../plan.md#4-hurdles-and-which-phase-clears-each)).
A finished game has nothing left to hide, so scoping replay to `status = 'COMPLETED'` removes the
requirement entirely rather than working around it.

The escape hatch, if redacted mid-game replay is ever genuinely needed: store one pre-redacted
event JSON per seat alongside the raw one (N× storage, trivial at 2–6 players, zero decode). **Do
not build it speculatively.**

This makes the completed-game check a **security boundary, not a convenience filter** — write it
like one.

---

## Tasks

### 1. `http/ReplayHandlers.java` — the endpoints

Admin-gated with the existing `X-Admin-Token` (`AdminHandlers.ADMIN_TOKEN_HEADER`), following
`AdminHandlers`' constant-time compare. All paths under `/admin/replay` so the gate is uniform and
obvious.

| Method & path | Returns |
|---|---|
| `GET /admin/replay/games?status=&limit=&before=` | Listing: `[{gameId, players, ruleset, seed, status, createdAt, endedAt, commandCount, lastSeq, engineVersion, catalogSchemaVersion, outcome}]` |
| `GET /admin/replay/games/{id}` | One game's full metadata — the header a replay client needs before it starts. |
| `GET /admin/replay/games/{id}/events?from=&to=&limit=` | `{apiVersion, gameId, from, to, nextFrom, events:[{apiVersion, seq, event}]}` |
| `GET /admin/replay/games/{id}/commands?from=&to=&limit=` | The command log, `{firstSeq, eventCount, actor, command, committedAt}`. |
| `GET /admin/replay/games/{id}/export` | The whole game as NDJSON (task 3). |

Requirements:

- **The event objects are byte-identical in shape to `OutboundJson.eventEnvelope(seq, event)`** —
  `{apiVersion, seq, event}`. A replay client and a live client must be able to share one event
  handler. Build the envelope through `OutboundJson` rather than hand-assembling the JSON, so the
  two can never drift.
- **Every path checks `status = 'COMPLETED'` first** and returns **409 Conflict** otherwise, with a
  body saying replay is available only for finished games and pointing at `/api/view` for live
  observation. This check is the redaction boundary — it is not a nicety.
- **Paging is mandatory, with a hard server-side cap** (`limit` default 1000, max 5000). A 3000-command
  game is ~10 000 events; an unpaged fetch is a memory spike on both ends. `nextFrom` is null at the
  end — do not make clients infer completion from a short page.
- Reject `to - from` beyond the cap rather than silently truncating. Silent truncation reads as
  "you have the whole game" when you do not.

### 2. `persistence/GameArchiveQueries.java` — the read side

The listing and metadata queries. Keeps SQL out of the handler, alongside P2's `EventArchive`
(which already covers the event range read) and a small `commandRange` addition for the command log.

`game_status_created_idx` from P0 serves the listing; no new indexes.

### 3. NDJSON export — one self-contained artifact

`GET /admin/replay/games/{id}/export` streams the whole game as newline-delimited JSON:

```
{"@record":"header","apiVersion":1,"gameId":"…","players":[…],"ruleset":{…},"seed":…,
 "engineVersion":"…","serverVersion":"…","catalogSchemaVersion":16,"catalogHash":"…",
 "createdAt":"…","endedAt":"…","outcome":{…}}
{"@record":"catalog","json":{…}}
{"@record":"command","firstSeq":1,"eventCount":1,"actor":"player1","command":{…}}
{"@record":"event","seq":1,"entryFirstSeq":1,"event":{…}}
…
```

- `@record` follows the existing `@`-prefixed discriminator convention (ch. 3) — collision-proof
  against real record components.
- **Stream it.** Write to the response as rows arrive; never materialize the game in memory.
- Records appear in a fixed order: header, catalog, then commands and events interleaved in `seq`
  order, so a consumer can process the file in one pass without buffering.
- Including the catalog is what makes the export **self-describing**: seed + ruleset + catalog +
  commands + events is everything needed to understand the game with no access to this database or
  this repo's state at the time. That is the archival unit.

### 4. `stream/ReplayChannel.java` — timed SSE playback (optional)

If a replay UI wants to *watch* rather than scrub, an SSE endpoint that emits stored events at a
configurable rate lets it reuse its live `EventSource` handler verbatim:

`GET /admin/replay/games/{id}/stream?from=&speed=`

- `speed` is events-per-second or a multiplier over recorded `committed_at` deltas.
- `id:` is the `seq`, `data:` is the same envelope — identical framing to `SseChannel`.
- Reuses `SseChannel`'s drain/close discipline; **does not** reuse `Subscriber` (there is no live
  writer to subscribe to).

Mark this optional. Ship tasks 1–3 and 5 first; add this only if a UI actually wants it — an
unused streaming endpoint is a maintenance cost with no consumer.

### 5. The drift harness — the highest-value deliverable here

A tool and a test that take an archived game and, under the **current** engine build:

1. Fold `game_entry` from `newGame(seed)` through `Engine.reduce` (`JournalFold.fromScratch`).
2. Encode each re-derived event with `OutboundJson`.
3. Diff, position by position, against the stored `game_event` JSON.

Three outcomes, each meaningful and each reported distinctly:

| Outcome | Meaning |
|---|---|
| **Identical** | The engine still reproduces this game exactly. |
| **Refused** | The current reducer rejects a recorded command — a breaking engine change. Report the `firstSeq`, the command, and the `Rejection`. |
| **Diverged** | Folds, but emits different events — a behavior change. Report the first differing `seq` and a JSON diff. |

Ship it as:

- **`ReplayDriftTest`** — runs against a small set of **checked-in golden NDJSON exports** (from
  task 3) committed under `src/test/resources/replay/`. Needs no database, so it runs in the normal
  suite on every build. Start with two: a full no-combat round, and a round carrying a real battle
  (reuse the scenarios the engine's own `EngineTest` golden replays already cover).
- **A CLI entry point** (`persistence/ReplayDriftMain`) that runs the same check over every
  `COMPLETED` game in a database and prints a summary. This is what you run after an engine
  milestone.

**Report, never auto-heal.** A diverged replay is a *finding* — sometimes a bug fix working as
intended (the engine's own persistence design explicitly wants a fixed reducer to re-derive
corrected history), sometimes a regression. The harness's job is to surface it with enough detail
to judge; it must never rewrite stored events to match.

This is what turns the archive from storage into a testing asset: every real game becomes a golden
replay for a project with 216 rules under continuous revision.

---

## Tests to write

| Test | Asserts |
|---|---|
| `ReplayHandlersTest` | Listing/metadata/events/commands return the documented shapes; the admin gate rejects a missing or wrong token with 401 and never leaks data; an unknown game id is 404. |
| `ReplayScopeTest` | **The security test.** An `ACTIVE` (and a `PROVISIONING`) game returns **409** on *every* replay path — events, commands, export, stream. Parameterize over all paths so a newly-added endpoint cannot silently skip the check. |
| `ReplayEnvelopeCompatibilityTest` | An event object from `/admin/replay/.../events` is structurally identical to the same event's live SSE `data:` payload for the same game and seq. This is what guarantees one client handler works for both. |
| `ReplayPagingTest` | `limit` is capped server-side; `nextFrom` is null exactly at the end; an over-range request is rejected rather than truncated; paging through the whole game yields every seq exactly once, in order. |
| `NdjsonExportTest` | Round-trips: export a game, re-read the NDJSON, assert header + catalog + every command + every event are present, in order, with nothing lost. Assert the response streams (does not buffer the whole game). |
| `ReplayDriftTest` | Golden exports replay identical under the current engine. Verify the harness detects both failure modes by feeding it a deliberately mutated golden (one altered event ⇒ **Diverged**; one command edited to an illegal one ⇒ **Refused**). A harness that has never been shown to fail is not a harness. |
| `ReplayWithoutEngineTest` (from P2, extended) | The whole replay serving path — listing through export — completes with `Engine.reduce` never called. Assert with a counting `Engine` decorator, not by inspection. |

## Exit checklist

- [ ] Replay endpoints exist, are admin-gated, and serve **completed games only** — enforced on
      every path and proven by a parameterized test.
- [ ] Event objects are byte-identical in shape to the live SSE envelope, built through `OutboundJson`.
- [ ] Paging is capped and never silently truncates.
- [ ] NDJSON export is self-contained (header + catalog + commands + events) and streams.
- [ ] The serving path calls no engine code, proven by a counting decorator.
- [ ] The drift harness runs as a test over checked-in goldens **and** as a CLI over a database,
      distinguishes Identical/Refused/Diverged, and has been shown to catch both failure modes.
- [ ] The harness reports and never rewrites stored events.
- [ ] Existing suite green with no database.

## Notes

- **Why admin-gated rather than player-visible?** Because replay is full-information. Once the
  spectator viewpoint question is resolved in the engine (ch. 5 / §6.1 — still open), a
  player-facing replay of one's own finished games is a small addition on top of this. Do not
  pre-build it against an unresolved redaction model.
- **Why NDJSON and not a zip or a custom binary?** Because it is greppable, streamable, diffable in
  code review, and consumable by one-line shell tooling. The archival unit should still be readable
  when nothing in this repo is.
- **The drift harness is the reason to prioritize this phase over a UI.** A replay UI is nice. A
  regression suite that replays every real game against a new engine build is a durable safety net
  for M11–M13, and it costs a fraction as much.

---

## As implemented (P4 — not started)

_Record here when the phase closes — especially any Refused/Diverged findings the first corpus run
turns up, which are engine findings and belong in the engine's plan docs too._
