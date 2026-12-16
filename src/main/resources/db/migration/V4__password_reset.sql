-- Optional email for password reset. Not unique and not verified: it's only where reset
-- codes go, so a typo just means no code arrives.
ALTER TABLE accounts ADD COLUMN email TEXT;

-- At most one live reset code per player; asking again replaces it.
-- Only a SHA-256 of the code is stored.
CREATE TABLE password_resets (
    player_id  TEXT PRIMARY KEY REFERENCES players (id),
    code_hash  BYTEA       NOT NULL,
    attempts   INT         NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at TIMESTAMPTZ NOT NULL
);
