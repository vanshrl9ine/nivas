-- BE3-14 (F-16): "My enquiries" links each listing and shows its card, so the
-- replica keeps the public display fields from ListingSnapshot. Public data
-- only (the same as the listing page); filled by the next snapshot of each
-- listing (listing's snapshot republish fills existing databases).

ALTER TABLE listing_ref
    ADD COLUMN ref             varchar(16),
    ADD COLUMN slug            varchar(200),
    ADD COLUMN locality_name   varchar(120),
    ADD COLUMN price           numeric(14, 2),
    ADD COLUMN cover_image_url varchar(500);
