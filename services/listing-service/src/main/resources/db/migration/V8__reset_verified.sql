-- "Verified" is no longer sold (DEC-05, BE1-09). Paid plans used to set the
-- badge on publish without anyone checking the listing, so every badge given
-- so far is withdrawn. Only an admin's POST /properties/{id}/verify sets it
-- from now on.
--
-- The row version moves so caches keyed by it (the SEO page ETag) and replicas
-- that compare versions take the change; updated_at stays, because the
-- listing's content did not change (it is the sitemap's lastModified).
-- Search learns of the change from the index rebuild in the launch runbook
-- (docs/runbooks/launch-backfill.md), which runs after this migration.
UPDATE properties
SET verified    = false,
    verified_at = NULL,
    version     = version + 1
WHERE verified OR verified_at IS NOT NULL;
