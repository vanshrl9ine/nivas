-- The sitemap feed (BE1-06) reads ACTIVE listings shard by shard in
-- listing_no order: shard n is listing_no in [n * 10000, (n + 1) * 10000).
-- listing_no never changes and is never reused, so a listing stays in its
-- shard for life and new listings only ever fill the last shards.
CREATE INDEX ix_properties_status_listing_no ON properties (status, listing_no);
