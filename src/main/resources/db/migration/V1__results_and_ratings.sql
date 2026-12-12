CREATE TABLE players (
    id           TEXT PRIMARY KEY,
    display_name TEXT        NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Source of truth. Ratings are always derived from CONFIRMED rows.
CREATE TABLE match_results (
    id              UUID PRIMARY KEY,
    submitted_by    TEXT        NOT NULL REFERENCES players (id),
    opponent        TEXT        NOT NULL REFERENCES players (id),
    submitter_games INT         NOT NULL CHECK (submitter_games >= 0),
    opponent_games  INT         NOT NULL CHECK (opponent_games >= 0),
    played_at       TIMESTAMPTZ NOT NULL,
    status          TEXT        NOT NULL CHECK (status IN ('PENDING', 'CONFIRMED', 'DISPUTED')),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    resolved_at     TIMESTAMPTZ,
    CHECK (submitted_by <> opponent),
    CHECK (submitter_games <> opponent_games)
);

CREATE INDEX match_results_opponent_status ON match_results (opponent, status);
CREATE INDEX match_results_submitter_status ON match_results (submitted_by, status);
CREATE INDEX match_results_confirmed_order ON match_results (played_at, id) WHERE status = 'CONFIRMED';

-- Derived: rebuilt in full by the rating worker. Safe to truncate at any time.
CREATE TABLE player_ratings (
    player_id         TEXT PRIMARY KEY REFERENCES players (id),
    rating            DOUBLE PRECISION NOT NULL,
    games_played      INT              NOT NULL,
    single_games_won  INT              NOT NULL,
    single_games_lost INT              NOT NULL,
    matches_won       INT              NOT NULL,
    matches_lost      INT              NOT NULL,
    games_won         INT              NOT NULL,
    games_lost        INT              NOT NULL
);

CREATE TABLE rating_changes (
    match_id   UUID             NOT NULL REFERENCES match_results (id),
    player_id  TEXT             NOT NULL REFERENCES players (id),
    seq        INT              NOT NULL,
    played_at  TIMESTAMPTZ      NOT NULL,
    before     DOUBLE PRECISION NOT NULL,
    after      DOUBLE PRECISION NOT NULL,
    PRIMARY KEY (match_id, player_id)
);

CREATE INDEX rating_changes_player ON rating_changes (player_id, seq);
