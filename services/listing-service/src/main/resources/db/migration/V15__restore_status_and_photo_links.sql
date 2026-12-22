-- B1-W2-9: a restore returns a listing to what it was when it was taken down. Null for listings taken down
-- before this; those restore to ACTIVE, as they always did.
ALTER TABLE properties ADD COLUMN taken_down_from varchar(20);
ALTER TABLE properties ADD COLUMN taken_down_closed_reason varchar(32);

-- W3-QA1-BE1-2: the same photo link on another seller's listing. Hash, because a link can be longer than a
-- btree entry may be, and it is only ever compared for equality.
CREATE INDEX ix_property_images_url ON property_images USING hash (url);
