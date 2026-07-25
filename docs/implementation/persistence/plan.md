# Persisting games to PostgreSQL — Implementation Plan

**Goal:** every game the server plays is durably saved in a central PostgreSQL database — the
command log, the events those commands emitted, and the metadata needed to make sense of them
later — and the server ships as a container with a Compose setup that stands the whole thing up.

Three phases, each detailed enough for a cold-start coding agent to execute:

| Phase | Title | Depends on | Goal |
|-------|-------|-----------|------|
| [P1](phases/p1-schema-and-config.md) | Schema, config, DB plumbing | S6 | Dependencies, `persistence` package, Flyway migration, connection pool, config. No behavior change. |
| [P2](phases/p2-postgres-journal.md) | `PostgresJournal` | P1 | Commands + events persisted transactionally; writer hardened; container resume. |
| [P3](phases/p3-containerization.md) | Dockerfile + Compose | P2 | `Dockerfile` for the server, `docker-compose.yml` for Postgres + server, ops config. |

Section references of the form (ch. N) point into [`../../design/`](../../design/); (§N) points into
[`../../architecture.md`](../../architecture.md).

---

## 1. The deployment model this targets

> A **manager** starts game sessions on demand. Each session is a **containerized server instance**
> holding a single game. Containers are **short-lived** and have no durable local disk.

Durability therefore lives outside the container, in a central database, and **container restart is
the ordinary way a game continues** — not an exceptional recovery path.

## 2. What gets stored

Three layers, with a strict hierarchy:

```
game          metadata + the re-foldable seed {players, ruleset, seed} + version stamps
  game_entry  the command log     — TRUTH     (state is only ever rebuilt from this)
  game_event  the emitted events  — DERIVED   (archival record of what actually happened)
```

**The rule that holds in every phase:** on load, state is rebuilt **only** by folding `game_entry`
commands through `Engine.reduce`.

Events are stored because commands alone do not preserve a game. `DurableJournal.fullFold` throws
when a recorded command is refused by the current reducer, and this engine reshapes its command set
at nearly every milestone — M7.3's battle stub (`Event.BattleStarted`/`BattleStubResolved`) was
deleted wholesale at M8.2/M8.6, `Event.BattleShortCircuited` at M8.6, `Command.BuildUnit` gained a
`destroys` field at M10.1, `OrderType.MOBILIZE` went from a no-op to requiring `PassMobilizeStep` at
M7.1. Each of those makes a journal written the week before unfoldable, and M11–M13 are still
ahead. The stored events are what keep a game from today readable in a year.

## 3. Why PostgreSQL fits

**Workload.** A full game is ~500–3000 commands, ~1–3 MB with events. The rate is human board-game
speed. There is **exactly one writer per game**, guaranteed by `GameHost`'s single-threaded executor
(ch. 2). Reads are sequential scans on restart.

**Latency.** A commit with `synchronous_commit=on` on the same network is ~1–5 ms — comparable to
or better than the local `FileDescriptor.sync()` in `DurableJournal.writeLineAndFsync` today.
`GameHost.submit` blocks on it, so it sits on the HTTP response path; at these rates that is
irrelevant.

**Ownership split.** The manager creates the `game` row; the container writes
`game_entry`/`game_event` directly.

## 4. Hurdles

The four things that make this more than a driver swap, plus one for deployment.

1. **`nextSeq` is burned before the append can fail.** `GameHost.java:184-185` does
   `nextSeq.getAndAdd(events.size())` *before* `journal.append(...)`. With a local fsync, append
   effectively never fails, so this is dormant. With a network round trip, every transient failure
   permanently burns a seq range — a gap in the total order that `GameHostConcurrencyTest` asserts
   against and that SSE resume (ch. 5) depends on. → **P2.**

2. **An ambiguous commit is indistinguishable from a lost one.** A network failure *during* commit
   may or may not have persisted the row. A naive retry double-appends; a naive rollback re-uses a
   seq that is already durable. **Mitigation:** make `append` internally idempotent — `PRIMARY KEY
   (game_id, first_seq)` + `ON CONFLICT DO NOTHING` + compare the stored command — so it always
   resolves to a *definitive* committed/not-committed before returning. → **P2.**

3. **Two containers can write one game.** A manager can decide a container died when it had not.
   The primary key already turns the second writer's insert into a failure rather than corruption;
   an `epoch` column bumped on start and checked on every append turns it into a clean, immediate
   error — one column, one `WHERE` clause. → **P2.**

4. **`OutboundJson` has never serialized a raw `Event`.** The drift alarm (`CodecContractTest`)
   covers `Command`, `RedactedEvent` and `Rejection` — **verified: not `Event`**. P2 stores raw
   events, so the alarm must be extended first, or a future engine event carrying an unknown id
   shape becomes a *runtime* write failure mid-game instead of a build failure. → **P2, first task.**

5. **The server cannot be built from `server/` alone.** `settings.gradle.kts` uses
   `includeBuild(rulesEngine)`, located by an upward directory search. A Docker build whose context
   is `server/` fails at configuration time with "rulesEngine not found in any ancestor". The build
   context must be the **parent** directory containing both checkouts. → **P3**, where it is spelled
   out in full.

## 5. The manager contract

What P1–P2 deliver, stated so a manager can be written against it in parallel.

**Provisioning:**
1. Manager `INSERT`s a `game` row: `id`, `players`, `ruleset`, `seed`, version stamps,
   `status = 'PROVISIONING'`.
2. Manager starts a container with `SCBG_GAME_ID=<id>` plus the DB connection variables.
3. Container bumps `epoch`, folds any existing `game_entry` rows, sets `status = 'ACTIVE'`, serves.

**Resume after a container dies:** identical — start a new container with the same `SCBG_GAME_ID`.
The epoch bump fences the old one out if it is somehow still alive.

**Completion:** the container sets `status = 'COMPLETED'` and `ended_at` when the game reaches
`Frame.GameOverFrame`.

**Standalone / dev:** with no `SCBG_GAME_ID`, the container provisions a fresh game itself and
writes its own `game` row. This is what `docker compose up` does.

## 6. Decisions

1. **Commands are truth; events are derived.** State is rebuilt only by folding commands.
2. **The `Journal` interface is the seam, unchanged.** `append`/`entriesFrom`/`size`/`seed` is
   already right — `PostgresJournal` is a new implementation behind it. `InMemoryJournal` and
   `DurableJournal` keep working untouched.
3. **Store the wire format.** Commands via `CommandCodec.encode`, events via `OutboundJson.encode`.
   One codec to maintain, already guarded by the drift alarm.
4. **`jsonb`, not `text`.** Queryable over the corpus. `jsonb` normalizes key order, so it is not a
   byte-for-byte round-trip; `CommandCodec.decode` is order-insensitive, so nothing breaks.
5. **In-memory persistence stays the default.** `SCBG_PERSISTENCE=memory` when unset, so the
   existing suite and the local dev loop need no database. An exit criterion on every phase.
6. **All JDBC lives in `scboardgame.server.persistence`**, ArchUnit-enforced in the same spirit as
   the existing facade ban. No handler, host, or codec class touches a `Connection`.
7. **Events are stored raw** (un-redacted). Redaction is per-viewer and happens on the way out
   (ch. 3); the archive is the full record.

## 7. Schema

One Flyway migration, `V1__initial_persistence.sql`, delivered in [P1](phases/p1-schema-and-config.md).

```sql
CREATE TABLE game (
    id                      uuid        PRIMARY KEY,
    api_version             integer     NOT NULL,     -- OutboundJson.API_VERSION at write time
    engine_version          text        NOT NULL,     -- build-injected; see P1 task 7
    server_version          text        NOT NULL,
    catalog_schema_version  integer     NOT NULL,     -- engine CATALOG_SCHEMA_VERSION

    -- The re-foldable seed: GameState.newGame(players, ruleset, seed).
    players                 jsonb       NOT NULL,     -- ["player1","player2"]
    ruleset                 jsonb       NOT NULL,     -- RulesetCodec.encode
    seed                    bigint      NOT NULL,

    epoch                   integer     NOT NULL DEFAULT 0,   -- fencing lease (hurdle 3)
    status                  text        NOT NULL DEFAULT 'PROVISIONING',
    last_seq                bigint      NOT NULL DEFAULT 0,

    created_at              timestamptz NOT NULL DEFAULT now(),
    started_at              timestamptz,
    ended_at                timestamptz,

    CONSTRAINT game_status_valid
        CHECK (status IN ('PROVISIONING', 'ACTIVE', 'COMPLETED', 'ABANDONED'))
);

CREATE INDEX game_status_created_idx ON game (status, created_at DESC);

-- THE DURABLE TRUTH. One row per committed (command -> events) batch.
-- The composite PK is simultaneously the idempotency key (hurdle 2) and the
-- split-brain guard (hurdle 3).
CREATE TABLE game_entry (
    game_id       uuid        NOT NULL REFERENCES game (id) ON DELETE CASCADE,
    first_seq     bigint      NOT NULL,
    event_count   integer     NOT NULL,
    actor         text,                               -- CommandActor.actorOf(command).leader()
    command       jsonb       NOT NULL,               -- CommandCodec.encode(command)
    epoch         integer     NOT NULL,
    committed_at  timestamptz NOT NULL DEFAULT now(),

    PRIMARY KEY (game_id, first_seq),

    -- Encodes an assumption the existing code already makes: GameHost computes
    -- lastSeq as `firstSeq + events.size() - 1`, and GameHost.resumeSeqFrom does the
    -- same -- both wrong for a zero-event batch. If this ever fires it is a genuine
    -- finding about the engine's "reduce always emits events" contract. Report it;
    -- do not relax it.
    CONSTRAINT game_entry_event_count_positive CHECK (event_count > 0),
    CONSTRAINT game_entry_first_seq_positive   CHECK (first_seq > 0)
);

-- DERIVED, archival. Raw (un-redacted) events, one row per seq.
CREATE TABLE game_event (
    game_id          uuid   NOT NULL,
    seq              bigint NOT NULL,
    entry_first_seq  bigint NOT NULL,
    event            jsonb  NOT NULL,                 -- OutboundJson.encode(event)

    PRIMARY KEY (game_id, seq),
    FOREIGN KEY (game_id, entry_first_seq)
        REFERENCES game_entry (game_id, first_seq) ON DELETE CASCADE
);
```

Both primary keys are the range-scan indexes the read paths need. Migrations are append-only: once
`V1` is applied anywhere, never edit it — add `V2`.

## 8. Configuration

| Variable | Default | Meaning |
|---|---|---|
| `SCBG_PERSISTENCE` | `memory` | `memory` \| `file` \| `postgres`. Default keeps every existing test database-free. |
| `SCBG_DB_URL` | — | `jdbc:postgresql://postgres:5432/scboardgame` |
| `SCBG_DB_USER` / `SCBG_DB_PASSWORD` | — | Credentials. From env or a file, never a CLI arg. |
| `SCBG_GAME_ID` | — | The `game.id` this container serves. Absent ⇒ provision a fresh game. |
| `SCBG_DB_MIGRATE` | `false` | `true` runs Flyway `migrate`; `false` runs `validate` and fails fast. |
| `SCBG_PORT` | `7070` | Listen port. |
| `SCBG_ADMIN_TOKEN` | random | Admin token; today minted randomly and printed at startup. |

## 9. Implementation status

| Phase | Status | Shipped |
|-------|:---:|---------|
| [P1](phases/p1-schema-and-config.md) | ✅ | Dependencies, `persistence` package, `V1__initial_persistence.sql`, `PersistenceConfig`/`Database`/`SqlErrors`/`BuildInfo`, ArchUnit JDBC confinement (proven to bite), `PostgresTestBase`. Original build on a Docker-less machine: 115 tests, 109 passed, 6 skipped. **Docker later became available; Testcontainers was bumped 1.20.4 → 1.21.4 (Docker 29 rejected 1.20.4's API negotiation outright), and `MigrationTest`/`SchemaConstraintTest` now run against real PostgreSQL 17 and pass** — part of the full suite's 190/190/0 result, see P2's row and ch. 10. No dependency version corrections needed. |
| [P2](phases/p2-postgres-journal.md) | ✅ | `host/JournalFold` (the single shared fold — `DurableJournalTest` passes **unedited**), `PostgresJournal` (definitive/idempotent/epoch-fenced `append`), `JournalFencedException`, `GameRegistry`, `CompletionRecorder`, `PersistenceException`; `GameHost` `nextSeq` rollback + `SubmitResult.Unavailable` + `onCommit`; `CommandHandler` 503/409; `ServerMain` resume-or-provision. Drift alarm extended to raw `Event` (83 subtypes, **no gap found**). Also **fixed a real P1 bug**: `SqlErrors.withRetries` wrapped unchecked exceptions, erasing `JournalFencedException`'s marker and turning a 409 fencing failure into a 503 retry-forever loop. Original build on a Docker-less machine: 190 tests, 150 passed, 40 skipped, 0 failed. **An adversarial review then found 1 Critical + 3 Major defects, all fixed** — the Critical one (F1) a real hole in the definitive-append contract (a retry of an already-committed batch could throw after the lease was revoked, making `GameHost` roll `nextSeq` back over a durable seq range). **Docker later became available. Result: 190 tests, 190 passed, 0 skipped, 0 failed against real PostgreSQL 17** (independently confirmed on a restarted Gradle daemon, with the container observed running mid-suite) — every one of the 40 previously-skipped tests, including F1's own regression tests, now runs and passes. **Read this precisely**: F1's regression tests passing is genuine evidence the fix behaves correctly under the exact commit/ACK-loss/lease-revocation state they construct; it is not proof that interleaving can never occur under a real, uncontrolled network race, since no test suite reliably forces that race to happen on its own — see the phase's "As implemented" note and ch. 6 for the precise statement. **The fold-timing measurement was taken**: a 447-command, 447-entry journal folds cold in 23.7 ms; the plan's 3000-command scenario was not reachable — every seed tried against the only catalog fixture that exists (`CatalogFixtures.m1Stub()`) reaches a conquest-point Normal Victory within roughly 250–500 commands, a property of current engine content, not a measurement shortfall. |
| [P3](phases/p3-containerization.md) | ✅ | `Dockerfile` (multi-stage, `eclipse-temurin:24-jdk`/`:24-jre`, non-root, `curl` installed explicitly for the healthcheck), `Dockerfile.dockerignore` (rewritten as an allowlist — the doc's sample blocklist would have missed an estimated ~5.7 GB across `assets/`/`ui-browser/`/`ui-console/`/`manager/`/`lfs/`), `docker-compose.yml` (Postgres + server, `depends_on: condition: service_healthy`), `.env.example`, `src/dist/bin/healthcheck` (mode `100755`), `ServerMain` `SCBG_PORT`/`SCBG_ADMIN_TOKEN` resolution. Three corrections found by inspection before Docker was available (git-context assumption, `.dockerignore` blocklist gaps, wrong ignore-file location) plus a fourth (Postgres/Flyway version alignment) — see the phase doc for detail. **Docker later became available and every row of the verification table was actually run.** Build succeeded (`docker buildx build -f server/Dockerfile .`, transferred context **17.61 MB** against ~5.6 GB of sibling directories — the allowlist genuinely works, confirmed by measurement, not `du` arithmetic); the negative case (`server/`-only context) correctly failed, though with a different error (a Docker-level `COPY ... not found`, not the predicted Gradle-configuration error — the doc's task-1 prose should note this); `docker compose up --build` brought up Postgres then the server with no connection failure; both services reported healthy; `/api/health` returned 200; a real 40-command / 67-event game was driven over HTTP and `game_entry`/`game_event` row counts matched exactly (40 and 67, `sum(event_count)` = 67); a pinned `SCBG_GAME_ID` resumed the same game across a restart (`epoch` 1→2, no duplicate rows, identical folded state) **after fixing a real bug**: `docker-compose.yml` was missing the line forwarding `SCBG_GAME_ID` from `.env` into the container's environment at all, silently breaking the documented resume workflow — fixed by adding `SCBG_GAME_ID: ${SCBG_GAME_ID:-}` to the compose file; data survived a full `docker compose down && up` cycle (`epoch` 2→3, same rows); the image runs as uid/gid 10001 (`scbg`), confirmed via `docker image inspect` and an actual `id` in a running container; image size measured at 463 MB on disk (≈114 MiB OCI content size), of which this project's own layers (`installDist` output + `curl` + user creation) total ≈17.8 MB, the rest being `eclipse-temurin:24-jre`. **One environment finding worth flagging**: this exact Docker 29.6.2 install shipped neither the `buildx` nor the `compose` CLI plugin by default (both had to be installed by hand into `~/.docker/cli-plugins/`, no root needed) — without them, `docker build` silently falls back to the legacy pre-BuildKit builder, which would never honor `Dockerfile.dockerignore` at all. Seat-token rotation on restart was observed and confirmed to be already-documented, deliberate P2 behavior, not a new defect. See the phase's "As implemented" note, "Real execution — Docker now available," for the full verification table and everything found. |

When a phase closes, record what shipped — and every correction found against the real database —
in an **"As implemented"** note at the bottom of that phase file, as
[`../phases/`](../phases/) already does. Then update this table.
