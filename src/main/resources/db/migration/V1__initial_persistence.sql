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
