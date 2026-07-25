# Schema & wire-format reference

The single source of truth for the DDL, the JSON shapes stored in it, and the SQL the write path
runs. Every phase document references this file rather than restating it.

The DDL below is delivered **in full by [P0](phases/p0-infrastructure.md)** as one Flyway
migration, including columns that only [P2](phases/p2-event-archive.md) and
[P3](phases/p3-lifecycle-and-fencing.md) start writing. That is deliberate: it lets P2 and P3 be
built in parallel with no shared file, and means no migration in this plan ever has to `ALTER` a
table the plan itself created.

---

## 1. The four tables and their standing

```
catalog_ref     immutable, content-addressed, shared across games
game            one row per session: metadata, the re-foldable seed, version stamps, lifecycle
  game_entry    the command log            — TRUTH
  game_event    the emitted events         — DERIVED   (never an input to state reconstruction)
  game_snapshot a serialized GameState     — CACHE     (may be absent, stale, or deleted)
```

## 2. DDL — `V1__initial_persistence.sql`

```sql
-- ---------------------------------------------------------------------------
-- catalog_ref: content-addressed catalog. Today every game references the one
-- built-in catalog. The table exists so that per-game catalogs (plan.md §5,
-- out of scope) become a data change, not a schema change.
-- ---------------------------------------------------------------------------
CREATE TABLE catalog_ref (
    hash            text        PRIMARY KEY,          -- lowercase hex SHA-256 of `json`
    schema_version  integer     NOT NULL,             -- engine CATALOG_SCHEMA_VERSION
    json            jsonb       NOT NULL,             -- CatalogExporter.toJson output
    created_at      timestamptz NOT NULL DEFAULT now()
);

-- ---------------------------------------------------------------------------
-- game: one row per session. Created by the manager (or by the container in
-- standalone mode); leased and driven by exactly one container at a time.
-- ---------------------------------------------------------------------------
CREATE TABLE game (
    id                      uuid        PRIMARY KEY,
    api_version             integer     NOT NULL,     -- OutboundJson.API_VERSION at write time

    -- Version stamps: what makes an archived game re-foldable, and what tells a
    -- future reader whether re-folding it is even meaningful.
    engine_version          text        NOT NULL,     -- build-injected engine commit/describe, P0
    server_version          text        NOT NULL,     -- build-injected server commit
    catalog_schema_version  integer     NOT NULL,
    catalog_hash            text        NOT NULL REFERENCES catalog_ref (hash),

    -- The re-foldable seed: GameState.newGame(players, ruleset, seed).
    players                 jsonb       NOT NULL,     -- ["player1","player2"] (IdCodec form)
    ruleset                 jsonb       NOT NULL,     -- RulesetCodec.encode
    seed                    bigint      NOT NULL,

    -- Lifecycle + fencing (written from P3; the columns exist from P0).
    epoch                   integer     NOT NULL DEFAULT 0,
    status                  text        NOT NULL DEFAULT 'PROVISIONING',
    last_seq                bigint      NOT NULL DEFAULT 0,

    created_at              timestamptz NOT NULL DEFAULT now(),
    started_at              timestamptz,
    ended_at                timestamptz,
    outcome                 jsonb,

    CONSTRAINT game_status_valid
        CHECK (status IN ('PROVISIONING', 'ACTIVE', 'COMPLETED', 'ABANDONED')),
    CONSTRAINT game_epoch_non_negative CHECK (epoch >= 0),
    CONSTRAINT game_last_seq_non_negative CHECK (last_seq >= 0)
);

CREATE INDEX game_status_created_idx ON game (status, created_at DESC);

-- ---------------------------------------------------------------------------
-- game_entry: THE DURABLE TRUTH. One row per committed (command -> events)
-- batch. `first_seq` is assigned by GameHost's single writer; the composite
-- primary key is simultaneously the idempotency key and the split-brain guard.
-- ---------------------------------------------------------------------------
CREATE TABLE game_entry (
    game_id       uuid        NOT NULL REFERENCES game (id) ON DELETE CASCADE,
    first_seq     bigint      NOT NULL,
    event_count   integer     NOT NULL,
    actor         text,                               -- CommandActor.actorOf(command).leader()
    command       jsonb       NOT NULL,               -- CommandCodec.encode(command)
    epoch         integer     NOT NULL,               -- the lease this row was written under
    committed_at  timestamptz NOT NULL DEFAULT now(),

    PRIMARY KEY (game_id, first_seq),

    -- Encodes an assumption the existing code already makes: GameHost computes
    -- lastSeq as `firstSeq + events.size() - 1`, and GameHost.resumeSeqFrom does
    -- the same, both of which are wrong for a zero-event batch. If this
    -- constraint ever fires it is a genuine finding about the engine's
    -- "reduce always emits events" contract — report it, do not relax it.
    CONSTRAINT game_entry_event_count_positive CHECK (event_count > 0),
    CONSTRAINT game_entry_first_seq_positive   CHECK (first_seq > 0)
);

-- ---------------------------------------------------------------------------
-- game_event: DERIVED, archival. Raw (un-redacted) events, one row per seq.
-- Written from P2. Never read to reconstruct state; never served to a seat.
-- ---------------------------------------------------------------------------
CREATE TABLE game_event (
    game_id          uuid   NOT NULL,
    seq              bigint NOT NULL,
    entry_first_seq  bigint NOT NULL,
    event            jsonb  NOT NULL,                 -- OutboundJson.encode(event)

    PRIMARY KEY (game_id, seq),
    FOREIGN KEY (game_id, entry_first_seq)
        REFERENCES game_entry (game_id, first_seq) ON DELETE CASCADE
);

-- ---------------------------------------------------------------------------
-- game_snapshot: PURE CACHE. Java-serialized GameState. Safe to delete at any
-- time. `engine_version` is stored so a snapshot written by a different engine
-- build is discarded rather than deserialized into a serialVersionUID error.
-- ---------------------------------------------------------------------------
CREATE TABLE game_snapshot (
    game_id        uuid        NOT NULL REFERENCES game (id) ON DELETE CASCADE,
    watermark      bigint      NOT NULL,
    state          bytea       NOT NULL,
    engine_version text        NOT NULL,
    created_at     timestamptz NOT NULL DEFAULT now(),

    PRIMARY KEY (game_id, watermark)
);
```

> The `game_entry` primary key is the range-scan index for fold-on-load; the `game_event` primary
> key is the range-scan index for replay paging. No additional indexes are needed at this scale —
> do not add speculative ones.

## 3. What goes in each JSON column

| Column | Produced by | Notes |
|---|---|---|
| `game.players` | `IdCodec.encode` per `PlayerId` → `["player1","player2"]` | Order is significant — it is the `PVector` order `GameState.newGame` receives. |
| `game.ruleset` | `RulesetCodec.encode(ruleset)` | Hand-written codec; the generic decoder cannot rebuild `PSet<Variant>`. |
| `game.outcome` | P3; `GameStatus` + the terminal `Frame.GameOverFrame` facts | Free-form; for manager/listing use only, never re-read by the engine. |
| `game_entry.command` | `CommandCodec.encode(command)` | Symmetric — `CommandCodec.decode` reads it back. This is the only column on the reconstruction path. |
| `game_event.event` | `OutboundJson.encode(event)` on a **raw** `Event` | **Encode-only.** There is no decoder; see [plan.md §6 decision 5](plan.md#6-decisions-made-up-front). |
| `catalog_ref.json` | `CatalogJson.toJson(catalog)` | Straight passthrough to `CatalogExporter`. |

**On `jsonb` vs `text`.** `jsonb` normalizes key order and drops duplicate keys, so it is not a
byte-for-byte round-trip. `CommandCodec.decode` is order-insensitive, so nothing breaks. If a
tamper-evident hash chain over the log is ever wanted, add a `content_hash` column computed from
the canonical bytes *before* insert — do not switch the column to `text`.

**`catalog_hash`** is the lowercase hex SHA-256 of the UTF-8 bytes of `CatalogJson.toJson(catalog)`
as serialized by `OutboundJson.mapper()`. P0 adds a test asserting this is deterministic across
runs in one JVM and across two JVMs — `CatalogExporter` sorts its output, but that is an
assumption worth pinning rather than trusting.

## 4. The write path, in SQL

### 4.1 Append (P1) — idempotent and fenced, in one round trip

The single statement that makes hurdles 2 and 3 of [plan.md §4](plan.md#4-hurdles-and-which-phase-clears-each)
tractable:

```sql
INSERT INTO game_entry (game_id, first_seq, event_count, actor, command, epoch)
SELECT :game_id, :first_seq, :event_count, :actor, :command::jsonb, :epoch
WHERE EXISTS (SELECT 1 FROM game WHERE id = :game_id AND epoch = :epoch)
ON CONFLICT (game_id, first_seq) DO NOTHING;
```

Interpreting the update count:

- **1 row** — committed. Done.
- **0 rows** — ambiguous by construction. Exactly one of three things happened; disambiguate with
  one follow-up query and **never guess**:

```sql
SELECT e.command, g.epoch AS current_epoch
FROM game g LEFT JOIN game_entry e ON e.game_id = g.id AND e.first_seq = :first_seq
WHERE g.id = :game_id;
```

| Result | Meaning | Action |
|---|---|---|
| `command` is our own encoded command | A previous attempt did commit (an ambiguous network failure) | **Success.** Return normally. |
| `command` is a *different* command | Another writer owns this seq → split-brain | Throw a fatal `JournalFencedException`. Do not retry. |
| `command` is null and `current_epoch != :epoch` | Our lease was revoked | Throw `JournalFencedException`. |
| `command` is null and `current_epoch = :epoch` | Should be impossible | Throw `IllegalStateException` — a real bug, fail loudly. |

### 4.2 Append with events (P2) — one transaction

```sql
BEGIN;
  -- 4.1's statement; abort the transaction on any non-success outcome
  INSERT INTO game_event (game_id, seq, entry_first_seq, event) VALUES (…), (…), …;
  UPDATE game SET last_seq = :last_seq WHERE id = :game_id AND epoch = :epoch;
COMMIT;
```

Batch the `game_event` inserts (`addBatch`/multi-row `VALUES`) — a multi-event cascade can emit a
dozen rows and they must not cost a dozen round trips. `last_seq` is maintained here so the manager
can observe progress without scanning `game_entry`.

### 4.3 Fold-on-load (P1)

```sql
SELECT seed-bearing columns FROM game WHERE id = :game_id;
SELECT first_seq, event_count, actor, command
FROM game_entry WHERE game_id = :game_id ORDER BY first_seq;
```

Then exactly what `DurableJournal.fullFold` already does: `GameState.newGame(players, ruleset,
seed)` and `engine.reduce` per command, in order, **never** `GameHost.submit`. P1 extracts that
loop into a shared `host/JournalFold` so there is one implementation, not two.

### 4.4 Epoch lease (P3)

```sql
UPDATE game
SET epoch = epoch + 1,
    status = CASE WHEN status = 'PROVISIONING' THEN 'ACTIVE' ELSE status END,
    started_at = COALESCE(started_at, now())
WHERE id = :game_id AND status IN ('PROVISIONING', 'ACTIVE')
RETURNING epoch;
```

No rows returned ⇒ the game is `COMPLETED`/`ABANDONED` or does not exist. The container must
refuse to start rather than resurrect a finished game.

## 5. Connection and session settings

Applied per connection (P0), because the defaults are wrong for a writer that blocks an HTTP
response:

| Setting | Value | Why |
|---|---|---|
| `synchronous_commit` | **`on`** (leave default) | `GameHost.submit` promises the caller the command is durable before returning. **Never set this to `off`** — it silently converts the durability contract into a lie. |
| `statement_timeout` | `5000` ms | A hung statement otherwise wedges the single writer thread, and with it the entire game (hurdle 9). |
| `idle_in_transaction_session_timeout` | `10000` ms | Backstop against a leaked transaction pinning a connection. |
| `application_name` | `scbg-game-<gameId>` | Makes `pg_stat_activity` immediately legible when a game misbehaves. |
| HikariCP `maximumPoolSize` | `4` | One writer + occasional reads. Larger is waste; a game container is not a web app. |
| HikariCP `connectionTimeout` | `3000` ms | Bounded, and shorter than `statement_timeout`. |
| JDBC `socketTimeout` | `10` s | Last-resort guard against a silently dead TCP connection. |
| JDBC `tcpKeepAlive` | `true` | Detect a dead peer across a container restart. |

## 6. Retry policy

Retries are **only** safe because §4.1 is idempotent. Classify by `SQLState`:

| Class | Examples | Policy |
|---|---|---|
| `08*` — connection exception | `08006`, `08003` | Retry up to 3× with 50/200/500 ms backoff. |
| `40001` / `40P01` — serialization / deadlock | | Retry up to 3×. Should not occur (single writer), so **log at WARN** if it does. |
| `57P01` — admin shutdown | failover | Retry up to 3×. |
| `23505` — unique violation | | Never reachable (`ON CONFLICT DO NOTHING`). If seen, fail loudly. |
| everything else | constraint violation, syntax, auth | **Do not retry.** Definitive failure. |

On definitive failure `append` throws, `GameHost` rolls `nextSeq` back (P1), and the command is
rejected. **The game refuses commands rather than accepting them and losing them.** That is the
correct trade and should be stated in the operator-facing error.

## 7. Environment configuration

| Variable | Default | Meaning |
|---|---|---|
| `SCBG_PERSISTENCE` | `memory` | `memory` \| `file` \| `postgres`. Default keeps every existing test and the local dev loop database-free. |
| `SCBG_DB_URL` | — | `jdbc:postgresql://host:5432/scboardgame` |
| `SCBG_DB_USER` / `SCBG_DB_PASSWORD` | — | Credentials. Password read from env/file, never a CLI arg. |
| `SCBG_GAME_ID` | — | The `game.id` this container serves. Absent ⇒ provision a fresh game (standalone/dev). |
| `SCBG_DB_MIGRATE` | `false` | `true` runs Flyway `migrate`; `false` runs `validate` and fails fast. Game containers use `false` (hurdle 8). |
| `SCBG_DB_STATEMENT_TIMEOUT_MS` | `5000` | Override for slow environments. |

## 8. Retention, size, and cleanup

A 3000-command game is roughly 1–3 MB across `game_entry` + `game_event`. Ten thousand games is
tens of GB — well within one instance.

- `game_snapshot` is the only prunable-by-default table: delete all but the newest row per game,
  and delete every row whose `engine_version` differs from the running build.
- `ON DELETE CASCADE` from `game` means retiring a game is a single `DELETE FROM game WHERE id = ?`.
- Do **not** build automated archival to object storage yet ([plan.md §5](plan.md#5-explicitly-out-of-scope)).
