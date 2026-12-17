-- Every change one account makes to another account's standing, and every
-- change the system makes on its own (the NIVAS_ADMIN_EMAILS bootstrap).
--
-- V2 is reserved for password reset tokens, which land in the same release.
-- Do not run this against a long-lived database before V2 exists: Flyway
-- would then refuse V2 as out of order.
--
-- No personal data: accounts appear by id only, never by email or phone, so
-- the audit survives account deletion (which anonymises the users row) without
-- keeping what the deletion removed. For the same reason there is no foreign
-- key: an audit row must never block, or be removed with, the account it is about.

CREATE TABLE admin_audit (
    id             bigserial    PRIMARY KEY,
    occurred_at    timestamptz  NOT NULL DEFAULT now(),
    -- SYSTEM: identity-service itself (the bootstrap). ADMIN: a signed-in admin.
    actor_type     varchar(16)  NOT NULL,
    actor_user_id  uuid,
    action         varchar(40)  NOT NULL,
    target_user_id uuid         NOT NULL,
    previous_value varchar(64),
    new_value      varchar(64),
    reason         varchar(500),

    CONSTRAINT ck_admin_audit_actor CHECK (
        (actor_type = 'SYSTEM' AND actor_user_id IS NULL)
        OR (actor_type = 'ADMIN' AND actor_user_id IS NOT NULL))
);

-- "What happened to this account, newest first", which is also how the
-- bootstrap finds whether it was the one that granted a user's ADMIN role.
CREATE INDEX ix_admin_audit_target ON admin_audit (target_user_id, id DESC);
