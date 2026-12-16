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

2. **Rebuild the search index.** The backfill writes no events, so search learns
   the refs, slugs and canonical cities from a rebuild. Sign in as an ADMIN
   (identity's `NIVAS_ADMIN_EMAILS`, BE3-01) and call, through the gateway:

   ```sh
   curl -X POST -H "Authorization: Bearer $ADMIN_TOKEN" "$API/api/v1/admin/index/rebuild"
   curl -H "Authorization: Bearer $ADMIN_TOKEN" "$API/api/v1/admin/index"
   ```

   The second call must answer `"rebuildRecommended": false`.

## Checks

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
