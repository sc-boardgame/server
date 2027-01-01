-- What was said in a game, so that a restarted server still has it. Kept for 31 days at most.
CREATE TABLE chat_message (
    game_id  uuid        NOT NULL REFERENCES game (id) ON DELETE CASCADE,
    id       bigint      NOT NULL,
    seat     text        NOT NULL,
    ai       boolean     NOT NULL,
    said_at  timestamptz NOT NULL,
    text     text        NOT NULL,

    PRIMARY KEY (game_id, id)
);

CREATE INDEX chat_message_said_at_idx ON chat_message (said_at);
