# Launch backfill: listing refs, slugs and canonical cities

Run once per environment when round-2 listing-service is first deployed over
round-1 data. Nothing here is needed on a fresh database.

## What happens

1. **Migrate.** Starting listing-service applies `V6` (city registry, locality URL
   slugs, aliases), `V7` (ref, listing number, closed time, seller type) and the
   Java migration `V7_1__backfill_listing_refs`, which:
   - rewrites every listing whose city the registry knows under another spelling
     (`bengaluru`, `Bangalore`, `bombay`, ` Pune `) to the canonical name and the
     registry's state;
   - sets `closed_at = updated_at` on SOLD, RENTED, ARCHIVED and EXPIRED listings
     that have none;
   - gives every listing without one a random 8-character ref, 500 rows at a
     time;
   - makes `public_ref` NOT NULL.

   It only touches rows that still need it, so a retry after a failure is safe.
   The migration logs, at WARN, every city it could not match, with its listing
   count:

   ```
   Listing backfill: city 'qatown18588' is not in the registry (5 listings); left as it is
   ```

   Those listings keep their city and get a ref; their slug falls back to the
   slugified city. Decide per city: add it to the registry (a migration), or
   archive the listings (test data).

2. **Republish every listing snapshot.** The backfill and the badge reset
   (`V8`) write no events, so every replica (monetization `listing_ref`,
   analytics `listing_facts`, lead `listing_ref`, search) still holds the old
   city spellings, no refs and old badges. Without this, a checkout on an old
   listing books scope `bangalore`, which no city page serves. As an ADMIN
   (identity's `NIVAS_ADMIN_EMAILS`, BE3-01), through the gateway:

   ```sh
   curl -X POST -H "Authorization: Bearer $ADMIN_TOKEN" "$API/api/v1/admin/listings/snapshots/republish"
   ```

   It answers `{"republished": <n>}` with `n` = `SELECT count(*) FROM properties`.
   Every listing's `version` goes up by one (replicas ignore a snapshot that is
   not newer) and `updated_at` is unchanged. It runs in batches of 200, one
   transaction each; running it again is harmless. Wait for the consumers to
   drain (consumer lag 0 on `nivas.listing.v1`) before the next step. qa1's UAT
   stack runs this too.

   Then republish users the same way, so lead's `user_contacts` and listing's
   `seller_profiles` are complete (B3-W1-2):

   ```sh
   curl -X POST -H "Authorization: Bearer $ADMIN_TOKEN" "$API/api/v1/admin/users/republish"
   ```

   It answers `{"published": <n>}`; running it again is harmless. It also marks
   every disabled seller in `seller_profiles.enabled` and archives whatever they
   still have open. Listing's V16 marks only those whose listings were archived
   when they were disabled, so run this after V16 is deployed.
   It also makes engagement and notification delete what they still hold for
   accounts that were deleted before `UserChanged` carried `deleted`. Run it
   again if a deleted account's event is ever parked on `nivas.user.v1.DLT`: a
   parked event means that person's saved data was not deleted.

3. **Rebuild the search index.** Search also learns the refs, slugs and
   canonical cities from a rebuild. Sign in as an ADMIN
   (identity's `NIVAS_ADMIN_EMAILS`, BE3-01) and call, through the gateway:

   ```sh
   curl -X POST -H "Authorization: Bearer $ADMIN_TOKEN" "$API/api/v1/admin/index/rebuild"
   curl -H "Authorization: Bearer $ADMIN_TOKEN" "$API/api/v1/admin/index"
   ```

   The second call must answer `"rebuildRecommended": false`.

## Checks

- Replicas after step 2: monetization `SELECT DISTINCT city_slug FROM listing_ref`
  has only registry slugs (no `bangalore`); lead `SELECT DISTINCT city FROM listing_ref`
  has only canonical names.

- `GET /internal/listings/snapshots?limit=500` (service token) returns `ref` and
  `slug` on every item.
- `GET /api/v1/search?size=100` has `ref` and `slug` on every card and one
  spelling per city.
- `SELECT count(*) FROM properties WHERE public_ref IS NULL` is 0 (the column is
  NOT NULL, so this is a formality).
- Verified badges (BE1-09, DEC-05): `V8__reset_verified` withdraws every badge in
  the same deploy. `SELECT count(*) FROM properties WHERE verified` is 0, and
  after the rebuild `GET /api/v1/search?size=100` has no `"verified":true`
  (search's own reset is BE2-07). Only an admin's
  `POST /api/v1/properties/{id}/verify` sets a badge from then on.
