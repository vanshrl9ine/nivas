-- BE3-18 (F-38): the listing's URL slug, from the snapshot, so compare and the
-- shortlist cards can link to /properties/{slug}-{ref} without asking
-- listing-service. Null until the listing's next snapshot.
ALTER TABLE listing_ref ADD COLUMN slug varchar(200);
