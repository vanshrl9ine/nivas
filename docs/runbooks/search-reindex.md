# Runbook: rebuild the search index

Owner: search-service (be2). Use this when search-service logs that the live index mapping is older than the
code's, after a backfill that changes listing data in bulk (merge rule 4: after BE1-03), or when search results
disagree with listing-service.

**Run it once on every stack (local, CI demo, UAT, production) after deploying the wave-1 search-service.** The
BE2-01 mapping added `ref`, `slug`, `citySlug`, `localityUrlSlug`, `sellerType`, `addressVisibility` and
`conquestOptOut`; documents indexed before it lack them. The similar-homes rail (same `citySlug`, owner excluded,
opt-outs respected) then misses or mis-filters those homes (B2-W1-4), and city-slug and seller-type filters miss
them. qa1's UAT runbook carries this step.

## What a rebuild does

`POST /api/v1/admin/index/rebuild` creates a new index with the current mapping, fills it from listing-service's
internal snapshot walk (`/internal/listings/snapshots`, keyset pages), points the `properties` alias at it and
deletes the old index. Search keeps serving the old index until the swap. Kafka listing events that arrive during
the rebuild are written to both the live alias and the new index (every instance reads the index being built from
Redis key `search:index:building`, which expires after 2 hours), so nothing is lost. Only one rebuild runs at a
time (a second call is 409). Redis must be up for the rebuild.

## Steps

1. Check the status (ADMIN bearer):
   `GET /api/v1/admin/index` → `{"liveMappingVersion":1,"codeMappingVersion":2,"rebuildRecommended":true}`.
2. Make sure listing-service is up and any backfill it needs has finished (for round 2: BE1-03's V7_1 backfill of
   refs, slugs and canonical cities).
3. Start the rebuild: `POST /api/v1/admin/index/rebuild`. It answers when done with
   `{"index":"properties-<timestamp>","indexed":<count>}`. Compare `indexed` with the number of listings
   listing-service holds that are not drafts.
4. Check again: `GET /api/v1/admin/index` must read `rebuildRecommended:false`.
5. Spot checks: `GET /api/v1/search?city=bengaluru` returns cards with `ref`, `slug`, `citySlug`;
   `GET /api/v1/seo/sitemap/buckets` returns buckets with `sellerType`.

## If it fails

- The call answers an error and the new index is deleted; the alias still points at the old index, so search keeps
  working on the old data. Fix the cause (usually listing-service unreachable) and run it again.
- 409 "A rebuild is already running": wait for the running one; its result is in the search-service log
  ("Rebuilt search index ... with N listings").

## Mapping versions

| Version | Change | Rebuild needed |
|---|---|---|
| 1 | Round 1 fields | - |
| 2 | `ref`, `slug`, `citySlug`, `localityUrlSlug`, `sellerType`, `addressVisibility`, `conquestOptOut` (BE2-01) | Yes, after BE1-03's backfill; until then search derives `citySlug`, `localityUrlSlug` and `slug`, and `ref`/`sellerType` are null on old documents |
