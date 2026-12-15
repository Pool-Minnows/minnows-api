-- Records are now sessions (runs of games between the same two players) plus games.
ALTER TABLE player_ratings
    DROP COLUMN single_games_won,
    DROP COLUMN single_games_lost,
    DROP COLUMN matches_won,
    DROP COLUMN matches_lost,
    ADD COLUMN sessions_won  INT NOT NULL DEFAULT 0,
    ADD COLUMN sessions_lost INT NOT NULL DEFAULT 0,
    ADD COLUMN sessions_tied INT NOT NULL DEFAULT 0;

-- Derived, like player_ratings: rebuilt in full by the rating worker.
CREATE TABLE sessions (
    id          UUID PRIMARY KEY,           -- the session's first result
    player_a    TEXT        NOT NULL REFERENCES players (id),
    player_b    TEXT        NOT NULL REFERENCES players (id),
    games_a     INT         NOT NULL,
    games_b     INT         NOT NULL,
    started_at  TIMESTAMPTZ NOT NULL,
    ended_at    TIMESTAMPTZ NOT NULL,
    result_ids  UUID[]      NOT NULL
);

CREATE INDEX sessions_player_a ON sessions (player_a, started_at);
CREATE INDEX sessions_player_b ON sessions (player_b, started_at);
