-- Username + password login. The username is the player id.
CREATE TABLE accounts (
    player_id           TEXT PRIMARY KEY REFERENCES players (id),
    password_hash       TEXT        NOT NULL, -- Argon2id, PHC string format
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    password_changed_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Logged-in devices. Only a SHA-256 of each token is stored.
CREATE TABLE auth_tokens (
    token_hash   BYTEA PRIMARY KEY,
    player_id    TEXT        NOT NULL REFERENCES players (id),
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_used_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at   TIMESTAMPTZ NOT NULL
);

CREATE INDEX auth_tokens_player ON auth_tokens (player_id);
