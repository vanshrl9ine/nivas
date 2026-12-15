-- identity-service owns accounts and nothing else. Every other service refers
-- to a user by id only, and learns about accounts from nivas.user.v1.

CREATE EXTENSION IF NOT EXISTS citext;

CREATE TABLE users (
    id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    -- Nullable: an account created by phone OTP has neither until the owner
    -- adds them. UNIQUE still applies to every non-null value.
    email          citext,
    password_hash  text,
    full_name      varchar(120) NOT NULL,
    phone          varchar(20),
    phone_verified boolean     NOT NULL DEFAULT false,
    role           varchar(16) NOT NULL DEFAULT 'SEEKER',
    enabled        boolean     NOT NULL DEFAULT true,
    email_verified boolean     NOT NULL DEFAULT false,
    created_at     timestamptz NOT NULL DEFAULT now(),
    updated_at     timestamptz NOT NULL DEFAULT now(),
    version        bigint      NOT NULL DEFAULT 0,

    CONSTRAINT uq_users_email UNIQUE (email),
    CONSTRAINT ck_users_role CHECK (role IN ('SEEKER', 'OWNER', 'AGENT', 'ADMIN')),
    -- Every account must have some way to sign in.
    CONSTRAINT ck_users_can_sign_in CHECK (
        (email IS NOT NULL AND password_hash IS NOT NULL) OR phone_verified)
);

-- A verified number identifies exactly one account. Unverified numbers are just
-- contact details and may repeat (a shared office line, a typo).
CREATE UNIQUE INDEX uq_users_verified_phone ON users (phone) WHERE phone_verified;
