-- ---------------------------------------------------------------------------
-- The launch catalogue: nothing sells a "verified" badge (DEC-05, BE2-07).
--
-- A badge that anyone can buy tells a seeker nothing about the home, so paid
-- plans stop carrying it. listing-service stops acting on auto_verify and
-- resets existing badges in its own migration (BE1-09); this side makes sure
-- no package grants it any more and no package copy promises it.
--
-- Deliberately NOT done here: deactivating any package. Whether a placement
-- package is on sale is decided at runtime by the surface delivery gate
-- (NIVAS_PLACEMENT_SURFACES_LIVE, BE2-13), which keeps a package off sale until
-- its surface is delivered and puts it on sale once it is (DEC-12). Setting
-- active=false here would take packages off sale in a way no flag could undo.
-- ---------------------------------------------------------------------------

UPDATE packages SET auto_verify = false, updated_at = now() WHERE auto_verify;

UPDATE packages
SET description = 'Five live listings at a time, for 90 days.', updated_at = now()
WHERE code = 'LISTING_5';

-- The column stays (entitlement events still carry the flag, always false now),
-- but it can no longer be switched back on by a data fix or a new package row.
ALTER TABLE packages
    ADD CONSTRAINT ck_packages_no_auto_verify CHECK (NOT auto_verify);

-- Nor can package copy promise a badge again.
ALTER TABLE packages
    ADD CONSTRAINT ck_packages_no_verified_claim CHECK (
        description IS NULL OR description !~* 'verif');
