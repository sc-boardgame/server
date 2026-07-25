# Persistence to PostgreSQL — Implementation Plan

This document is the **index and build order** for moving the server's durable game record from
S6's local JSONL file ([`DurableJournal`](../../../src/main/java/scboardgame/server/host/DurableJournal.java))
to a **central PostgreSQL database**, and for extending it from "enough to restart one process" to
"enough to replay an entire finished game later."

It mirrors the discipline of [`../plan.md`](../plan.md): walking-skeleton-first, each phase ends
with a clear exit criterion, the risky bets proven before the easy surface area is filled in, and
**each phase has its own executable document** under [`phases/`](phases/) detailed enough for a
cold-start coding agent — file-by-file tasks, exact tests, and an exit checklist.

Read this file for the shape and sequencing, then open the phase file you're implementing. The
shared DDL and wire formats live in [`schema.md`](schema.md) — every phase references it rather
than restating it.

Section references of the form (ch. N) point into [`../../design/`](../../design/). References of
the form (§N) point into [`../../architecture.md`](../../architecture.md).

---

## 1. Why this exists: the deployment model changed

S6 was designed for **one long-lived process, one game, one local file**. The target topology is
now different, and it invalidates the file:

> A **manager** starts game sessions on demand. Each session is a **containerized server instance**
> holding a single game. Containers are **short-lived** and have no durable local disk.

Three consequences drive everything below:

1. **Durability must leave the container.** A local file (and therefore SQLite, and therefore any
   embedded store) is in the same failure domain as the writer. "Write locally, upload at the end"
   is not a fallback — a mid-game crash would lose everything since the last upload, which is the
   exact failure durability exists to prevent.
2. **Container restart is the primary recovery path, not an edge case.** S6's fold-on-load was
   built as restart *insurance*; it is now the normal way a game continues.
3. **The commit path now crosses a network.** That is fine for latency (see §3) but it changes the
   *failure* characteristics of `GameHost`'s writer, and it surfaces two defects that are
   effectively dormant under local-fsync. Both are fixed in P1 (§4).

## 2. Why this is more than a driver swap: replay ≠ re-derivation

S6 stores **commands only**; events are re-derived by replaying through `Engine.reduce`. That is
correct for *re-derivation* — folding a log through the **fixed** engine to obtain corrected state,
exactly what the engine's [`architecture.md §7`](../../../../rulesEngine/docs/architecture.md)
argues for. It is **not sufficient for replay**, and the difference is the reason this plan has
more than one phase:

| | Needs | Survives an engine change? |
|---|---|---|
| **Re-derive** — fold the log through the *current* engine for corrected state | commands | **No, by design** |
| **Reproduce** — show what actually happened, as it happened | recorded events | **Yes**, needs no engine at all |

`DurableJournal.fullFold` **throws** when a recorded command is refused by the current reducer. For
this codebase that is not hypothetical — from the engine's own milestone log: M7.3's battle stub
(`Event.BattleStarted`/`BattleStubResolved`) was deleted wholesale at M8.2/M8.6;
`Event.BattleShortCircuited` was deleted at M8.6; `Command.BuildUnit` gained a `destroys` field at
M10.1; `OrderType.MOBILIZE` went from a no-op to requiring `PassMobilizeStep` at M7.1. Every one of
those makes a journal written the week before unreplayable, and M11–M13 are still ahead.

So the durable record grows a second, clearly-subordinate layer:

```
game            metadata + the re-foldable seed {players, ruleset, seed} + version stamps
  game_entry    the command log            — TRUTH     (state is only ever rebuilt from this)
  game_event    the emitted events         — DERIVED   (archival; never used to rebuild state)
  game_snapshot a serialized GameState     — CACHE     (may be absent, stale, or deleted)
```

**The rule that must survive every phase:** on load, state is rebuilt **only** by folding
`game_entry` commands through `Engine.reduce`. `game_event` is an archival/observability artifact
and a replay source; it is never an input to state reconstruction. `game_snapshot` can only ever
save work, never change the answer, and never fail a load (ch. 6's invariant, carried over intact).

## 3. Why PostgreSQL, and why not the alternatives

**Workload shape.** A full game is ~500–3000 commands, ~1–3 MB with events. The rate is human
board-game speed — one command every few seconds, peak maybe a few per second. There is **exactly
one writer per game**, guaranteed by `GameHost`'s single-threaded executor (ch. 2). Reads are
sequential full scans (recovery), seq range scans (backfill), and whole-game reads (replay).

**Latency.** A Postgres commit with `synchronous_commit=on` on the same cluster is ~1–5 ms —
comparable to or better than the local `FileDescriptor.sync()` in `DurableJournal.writeLineAndFsync`
today. `GameHost.submit` blocks on this, so it is on the HTTP response path; at board-game command
rates it is irrelevant.

**What Postgres buys beyond durability:** cross-game queries for the manager and for replay
listing, transactional multi-table writes (entry + events + `last_seq` in one commit), `jsonb`
indexing over the command/event corpus, one backup/PITR story, and one stateful service for both
the game journals and the manager's own session registry.

Rejected, with reasons:

| Option | Why not |
|---|---|
| **SQLite / any embedded store** | Same failure domain as an ephemeral container. Requires a per-session PVC to survive, which provisions in seconds, pins the pod to a node, and is heavy ops for a ~2 MB artifact. |
| **Object storage (S3/MinIO) as the live log** | No append. One object per command = thousands of tiny PUTs at ~50–100 ms each; buffering forfeits per-commit durability; multipart has a 5 MB minimum part size. Correct for *sealed archives* (§7), wrong for the hot path. |
| **Kafka / NATS JetStream** | JetStream is a defensible fit (durable per-game stream, replay by sequence), but you would still need a relational store for metadata queries, and the transport half is unused — SSE fan-out already happens inside the game process. Postgres does both jobs with one dependency. |
| **Routing writes through the manager** | Makes the manager a per-command bottleneck and a SPOF. The split is: **manager creates the `game` row; the container appends `game_entry`/`game_event` directly.** |

## 4. Hurdles, and which phase clears each

Called out explicitly because a plan that ignores these ships a correctness bug.

1. **`nextSeq` is burned before the append can fail.** `GameHost.java:184-185` does
   `nextSeq.getAndAdd(events.size())` *before* `journal.append(...)`. With a local fsync, append
   effectively never fails, so this is dormant. Put a network round-trip in that slot and transient
   failures become routine — each one permanently burns a seq range, breaking the gap-free total
   order that `GameHostConcurrencyTest` asserts and that SSE resume (ch. 5) depends on.
   → **P1.**

2. **An ambiguous commit is indistinguishable from a lost one.** A network failure *during* commit
   may or may not have persisted the row. A naive retry double-appends; a naive rollback of
   `nextSeq` re-uses a seq that is already durable. **Mitigation:** make `append` internally
   idempotent (`PRIMARY KEY (game_id, first_seq)` + `ON CONFLICT DO NOTHING` + compare the stored
   command), so it resolves to a *definitive* committed/not-committed before returning.
   → **P1.**

3. **Split-brain between two containers for the same game.** With a manager restarting containers,
   the manager can decide a container died when it had not; two instances then both append.
   **Mitigation:** the same primary key already turns the second writer's insert into a *failure*
   rather than corruption; an explicit `game.epoch` lease, bumped on container start and checked on
   every append, converts it into a clean, immediate, diagnosable error. This risk does not exist
   in the one-process-forever topology, so nothing in the current docs covers it.
   → **P3** (the column and the append-side check land in **P1** so the write path never has to
   change again).

4. **The in-memory entry list is unbounded.** Ch. 6's own "Known limits" — `entriesFrom` scans a
   list that grows with game length. A restart-heavy topology makes this worse, not better.
   **Mitigation:** bound it to the ch. 5 retention window (already a documented tuning knob, whose
   overflow behavior — `bootstrap-required` — is already implemented). *Not* a DB range query: see
   hurdle 5.
   → **P2.**

5. **There is no inbound `Event` decoder, and building one is a 70-variant project.** `CommandCodec`
   is symmetric; `OutboundJson` is **encode-only**. So stored event JSON cannot be turned back into
   typed `Event`s, which means SSE backfill (which needs typed events for
   `EventRedactor.redact`) **cannot** be served from the DB. **Mitigation:** two scope decisions —
   backfill stays in-memory but bounded (hurdle 4), and **replay is full-information and scoped to
   completed games** (§6, decision 5). Neither needs a decoder.
   → **P2, P4.**

6. **`OutboundJson` has never been asked to serialize a raw `Event`.** The drift alarm
   (`CodecContractTest`) covers `RedactedEvent`, `Rejection`, and `PlayerView` — not `Event`. P2
   stores raw events, so the alarm must be extended, or a future engine event carrying an unknown
   id shape becomes a *runtime* persistence failure mid-game.
   → **P2.**

7. **Raw events are full-information.** The archive contains every hidden hand. The
   redact-before-serialize rule (§4.1, ch. 3) must be extended to cover the new read paths, and
   enforced structurally rather than by convention.
   → **P2** (the ban), **P4** (the read API that honors it).

8. **Migrations run from N racing containers.** Flyway takes an advisory lock so it is safe, but
   it is still the wrong place for schema authority. **Mitigation:** the manager (or an init job)
   owns `migrate`; game containers only `validate` and fail fast on mismatch.
   → **P0.**

9. **A hung database must not wedge the writer thread forever.** `GameHost.submit` blocks on the
   writer; a JDBC call with no timeout blocks indefinitely and takes the whole game with it.
   **Mitigation:** connection + socket + `statement_timeout` settings, a bounded retry policy, and
   a definitive typed failure that rejects the command rather than accepting-and-losing it.
   → **P0** (config), **P1** (policy).

## 5. Explicitly out of scope

- **Per-game catalogs.** The eventual model is that core settings — and therefore the `Catalog` —
  may vary per game. **This plan does not build that.** It builds the *seam*: every game row
  carries `catalog_schema_version` and a `catalog_hash`, and the catalog is content-addressed in
  its own table. Today all games reference the single built-in catalog and the hash is computed
  from it at startup. What is deliberately **not** built: a catalog *importer*
  (`CatalogExporter` is export-only — there is no `fromJson`), or any mechanism for a container to
  be handed a different catalog. When that lands, it changes what fills `catalog_hash`; it does
  not change any table or any write path.
- **The manager itself.** This plan defines the contract a manager writes against (§7) and nothing
  more.
- **Rolling completed games out to object storage.** At ~2 MB/game, Postgres holds tens of
  thousands without complaint. Revisit when the table is actually large; the `game` row is already
  shaped to serve as the index if the body ever moves.
- **Multi-tenancy, auth beyond the existing admin token, HA, read replicas.**

## 6. Decisions, made up front

Recorded here so no phase has to re-litigate them.

1. **Commands are truth; events are derived; snapshots are cache.** State is rebuilt only by
   folding commands. Never relax this (§2).
2. **The `Journal` interface is the seam, unchanged.** `append`/`entriesFrom`/`size`/`seed` is
   already the right abstraction — `PostgresJournal` is a new implementation behind it, not a
   redesign. `InMemoryJournal` and `DurableJournal` both keep working.
3. **Store the wire format, not a new one.** Commands via `CommandCodec.encode`, events via
   `OutboundJson.encode`. One codec to maintain, already guarded by the drift alarm, and a stored
   record is directly consumable by the existing client.
4. **`jsonb`, not `text`.** Buys real queryability over the corpus ("every game where a Nuke was
   played"). Caveat: `jsonb` normalizes key order and drops duplicate keys, so it is not a
   byte-for-byte round-trip. `CommandCodec.decode` does not care about key order, so nothing
   breaks; if a tamper-evident hash chain over the log is ever wanted, add a `content_hash`
   column rather than switching to `text`.
5. **Replay is full-information and scoped to completed games.** Live observation is the redacted
   path (`GET /api/view` + SSE), unchanged. Replay of a *finished* game needs no redaction —
   everything is revealed at game end anyway — and this is what avoids building a 70-variant
   inbound event decoder (hurdle 5). **Documented upgrade path** if redacted mid-game replay is
   ever needed: store one pre-redacted event JSON per seat alongside the raw one (N× storage,
   trivial at 2–6 players, zero decode). Do not build it speculatively.
6. **In-memory persistence stays the default.** `SCBG_PERSISTENCE=memory` is the default so all
   existing tests and the local dev loop are untouched. Postgres is opt-in by config. This is an
   exit criterion on every phase, not a nicety.
7. **All JDBC lives in one package** (`scboardgame.server.persistence`), enforced by an ArchUnit
   rule in the same spirit as the existing facade ban. No handler, host, or codec class ever
   touches a `Connection`.

## 7. The manager contract (what P0–P3 deliver)

Stated here so the manager can be built in parallel against a stable surface.

**Provisioning a session:**
1. Manager `INSERT`s a `game` row: `id`, `players`, `ruleset`, `seed`, `catalog_hash`,
   version stamps, `status = 'PROVISIONING'`.
2. Manager starts a container with `SCBG_GAME_ID=<id>` and the DB connection env vars.
3. Container takes the epoch lease (`UPDATE game SET epoch = epoch + 1 ... RETURNING epoch`),
   folds any existing `game_entry` rows, sets `status = 'ACTIVE'`, and starts serving.

**Resuming after a container dies:** identical — start a new container with the same
`SCBG_GAME_ID`. The epoch bump fences the old one out if it is somehow still alive.

**Detecting completion:** the container sets `status = 'COMPLETED'`, `ended_at`, and `outcome`
when the game reaches `Frame.GameOverFrame`. The manager polls or watches for that and reaps.

**Reading a finished game:** the replay API (P4), or direct SQL against `game_entry`/`game_event`.

## 8. Cross-cutting conventions (upheld in every phase)

Additions to [`../plan.md §4`](../plan.md#4-cross-cutting-conventions-upheld-on-every-milestone),
which continues to apply in full.

- **Journal-as-truth.** No code path rebuilds `GameState` from `game_event` or from a snapshot
  alone. Enforced by test, not convention.
- **Redact before serialize, extended.** `game_event` holds raw, full-information events. No
  `http/` or `stream/` handler may read it. The only reader is the P4 replay path, which serves
  completed games only.
- **One JDBC package.** ArchUnit-enforced (decision 7).
- **Default off.** Every phase leaves `SCBG_PERSISTENCE=memory` working and the full existing
  suite green without a database.
- **Every schema change is a Flyway migration.** Never an ad-hoc `ALTER`. Migrations are
  append-only and never edited after they have been applied anywhere.
- **Timeouts on everything.** No JDBC call without a bounded timeout (hurdle 9).

---

## 9. Phases — the map

| Phase | Title | Critical path | Depends on | One-line goal |
|-------|-------|:---:|-----------|---------------|
| [P0](phases/p0-infrastructure.md) | Infrastructure, config, migrations | ● | S6 | Dependencies, `persistence` package + its ArchUnit ban, Flyway schema, Testcontainers harness, build-injected version stamps. No behavior change. |
| [P1](phases/p1-journal-port.md) | `PostgresJournal` + writer hardening | ● | P0 | `Journal` backed by Postgres, idempotent fenced appends, the `nextSeq` rollback fix, container resume. Restart recovery proven against a real DB. |
| [P2](phases/p2-event-archive.md) | Event archive + bounded backfill | ● | P1 | Persist raw events transactionally with their entry; extend the drift alarm to `Event`; bound the in-memory backfill list. Replay becomes *possible*. |
| [P3](phases/p3-lifecycle-and-fencing.md) | Lifecycle, epoch lease, manager seam | | P1 | `game` row state machine, epoch lease on startup, completion detection, `ServerMain` resume-or-provision, health reporting. |
| [P4](phases/p4-replay-api.md) | Replay read API + drift harness | | P2, P3 | Admin-gated replay endpoints over stored events, NDJSON export, and the re-fold-and-diff regression harness over the archived corpus. |

**P0→P1→P2 is the critical path** and must be built in order. P3 can be built in parallel with P2
by a second agent (they touch disjoint files: P2 owns `PostgresJournal.append` + `codec`, P3 owns
`ServerMain`/`bootstrap`/a new `GameRegistry`) — **except** that both must agree on the `game`
columns, which is why the full DDL lands once in P0 and is never re-opened. P4 depends on both.

### Sequencing rationale

- **P0 has no behavior change on purpose.** It lands the dependency, the package boundary, the
  schema, and the test harness in one reviewable chunk. If the schema is wrong, that is far
  cheaper to discover here than in P1.
- **The full DDL lands in P0**, including columns P2/P3 need (`epoch`, `status`, `last_seq`,
  `game_event`). Writing them in P0 means the parallel P2/P3 split has no shared file to fight
  over, and no migration ever has to `ALTER` a table this plan itself created.
- **P1 fixes the writer before anything depends on it.** Hurdles 1 and 2 are pre-existing latent
  defects; putting a network call in that slot is what makes them fire. Do not defer them.
- **P2 before P4** — there is nothing to replay until events are stored.
- **P3 is not on the critical path** because P1's resume path already works when handed a
  `gameId`; P3 is what makes it *automatic* and *safe against split-brain*.

---

## 10. Implementation status

| Phase | Status | Shipped |
|-------|:---:|---------|
| [P0](phases/p0-infrastructure.md) | ⬜ | |
| [P1](phases/p1-journal-port.md) | ⬜ | |
| [P2](phases/p2-event-archive.md) | ⬜ | |
| [P3](phases/p3-lifecycle-and-fencing.md) | ⬜ | |
| [P4](phases/p4-replay-api.md) | ⬜ | |

When a phase closes, record what shipped — and every correction discovered against the real
database — in an **"As implemented"** note at the bottom of that phase file, the same way
[`../phases/`](../phases/) does. Then update this table.
