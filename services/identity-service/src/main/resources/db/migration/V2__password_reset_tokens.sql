-- Password reset: an emailed link token or a texted code, valid 30 minutes,
-- usable once.
--
-- V2, filling the gap below V3 (admin audit, which merged first). Only
-- Testcontainers databases have run V3 so far, so every long-lived identity
-- database is still at V1 and applies V2 then V3 in order. Do not deploy
-- identity from a build that has V3 without this file (review B3-W0-1).

-- Only a SHA-256 of each secret is stored. A link token is 256 random bits, so
-- its hash is as good as a password hash. A 6-digit code is not, which is why a
-- code row also counts wrong guesses and dies after a few: the hash only keeps
-- the code out of plain sight, the attempt limit is what protects it.

CREATE TABLE password_reset_tokens (
    id          uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id     uuid         NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    -- EMAIL: a link token sent to the account's email address.
    -- SMS:   a 6-digit code sent to the account's verified phone.
    channel     varchar(8)   NOT NULL,
    secret_hash varchar(64)  NOT NULL,
    attempts    integer      NOT NULL DEFAULT 0,
    created_at  timestamptz  NOT NULL DEFAULT now(),
    expires_at  timestamptz  NOT NULL,
    -- Set when the token is spent: used for a reset, replaced by a newer
    -- request, or locked out after too many wrong codes.
    used_at     timestamptz,

    CONSTRAINT ck_password_reset_channel CHECK (channel IN ('EMAIL', 'SMS')),
    CONSTRAINT ck_password_reset_attempts CHECK (attempts >= 0)
);

-- A link token is looked up by its hash alone.
CREATE UNIQUE INDEX uq_password_reset_secret ON password_reset_tokens (secret_hash) WHERE channel = 'EMAIL';
-- A code is looked up by account: the live one, newest first.
CREATE INDEX ix_password_reset_live ON password_reset_tokens (user_id, channel, created_at DESC)
    WHERE used_at IS NULL;
