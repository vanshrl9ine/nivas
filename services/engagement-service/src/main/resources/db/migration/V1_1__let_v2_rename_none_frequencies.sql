-- Review B3-W2-1: V2 renames alert_frequency NONE to OFF before it replaces
-- V1's CHECK, which does not allow OFF, so V2 failed on every database that
-- has a NONE row (every demo and UAT stack seeded before wave 2).
--
-- This runs before V2 and widens V1's CHECK to accept both spellings, so V2's
-- UPDATE succeeds; V2 then installs the final CHECK (OFF only). V2 itself is
-- not edited, because some databases have already applied it.
--
-- A database that has already applied V2 gets this out of order
-- (spring.flyway.out-of-order) and must not lose V2's stricter CHECK, so the
-- block changes nothing unless the CHECK still forbids OFF.
DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM pg_constraint c
        JOIN pg_class t ON t.oid = c.conrelid
        WHERE t.relname = 'saved_searches'
          AND t.relnamespace = to_regnamespace(current_schema())
          AND c.conname = 'ck_saved_searches_freq'
          AND pg_get_constraintdef(c.oid) NOT LIKE '%OFF%'
    ) THEN
        ALTER TABLE saved_searches DROP CONSTRAINT ck_saved_searches_freq;
        ALTER TABLE saved_searches ADD CONSTRAINT ck_saved_searches_freq
            CHECK (alert_frequency IN ('NONE', 'OFF', 'INSTANT', 'DAILY', 'WEEKLY'));
    END IF;
END $$;
