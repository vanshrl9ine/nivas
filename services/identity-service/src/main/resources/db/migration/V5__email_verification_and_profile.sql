-- Account page (BE3-16, F-31) and agent profile (F-30).
--
-- Agent profile: shown on an agent's listings ("Agent · {agency} · RERA {state}
-- {number}"). Self-declared; moderators check numbers by hand on report.
ALTER TABLE users ADD COLUMN agency_name varchar(120);
ALTER TABLE users ADD COLUMN agent_rera_number varchar(50);
ALTER TABLE users ADD COLUMN agent_rera_state varchar(40);

-- A deleted account keeps none of them.
ALTER TABLE users DROP CONSTRAINT ck_users_deleted_is_anonymous;
ALTER TABLE users ADD CONSTRAINT ck_users_deleted_is_anonymous CHECK (
    deleted_at IS NULL
    OR (NOT enabled AND email IS NULL AND password_hash IS NULL AND phone IS NULL AND NOT phone_verified
        AND agency_name IS NULL AND agent_rera_number IS NULL AND agent_rera_state IS NULL));

-- Email verification links. The address being confirmed lives here, not in
-- users.email: an account's email changes only when the link for that exact
-- address is opened and posted, in the same update that marks it verified
-- (review B3-W0-3), so an unconfirmed address can never be matched to anything
-- (NIVAS_ADMIN_EMAILS included). Only a SHA-256 of the 256-bit link token is
-- stored; a link is usable once, and a newer request spends older ones.
CREATE TABLE email_verification_tokens (
    id          uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id     uuid         NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    email       citext       NOT NULL,
    secret_hash varchar(64)  NOT NULL,
    created_at  timestamptz  NOT NULL DEFAULT now(),
    expires_at  timestamptz  NOT NULL,
    used_at     timestamptz
);

CREATE UNIQUE INDEX uq_email_verification_secret ON email_verification_tokens (secret_hash);
CREATE INDEX ix_email_verification_live ON email_verification_tokens (user_id) WHERE used_at IS NULL;
