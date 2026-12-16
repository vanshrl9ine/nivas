-- Account deletion (BE3-04, F-31). A deleted account keeps its row, because
-- other services, leads and the audit refer to it by id, but loses everything
-- personal: email, phone, name and password are cleared and it is disabled for
-- good. Such a row has no way to sign in, which the original check forbade.
--
-- Email verification and the profile fields (BE3-16) move to V5.

ALTER TABLE users ADD COLUMN deleted_at timestamptz;

ALTER TABLE users DROP CONSTRAINT ck_users_can_sign_in;
ALTER TABLE users ADD CONSTRAINT ck_users_can_sign_in CHECK (
    deleted_at IS NOT NULL
    OR (email IS NOT NULL AND password_hash IS NOT NULL) OR phone_verified);

-- Deleted means anonymised and disabled, always together.
ALTER TABLE users ADD CONSTRAINT ck_users_deleted_is_anonymous CHECK (
    deleted_at IS NULL
    OR (NOT enabled AND email IS NULL AND password_hash IS NULL AND phone IS NULL AND NOT phone_verified));
