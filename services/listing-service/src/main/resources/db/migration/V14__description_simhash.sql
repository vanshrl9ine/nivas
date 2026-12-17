-- Automated publish checks (BE1-18, T-24): the 64-bit SimHash of a listing's
-- description, compared across sellers in the same city to flag copied text.
-- Null for descriptions under 200 characters. Listings saved before this get
-- theirs on their next save, or when a check first compares them.
ALTER TABLE properties ADD COLUMN description_simhash bigint;

CREATE INDEX ix_properties_active_city_simhash ON properties (city)
    WHERE status = 'ACTIVE' AND description_simhash IS NOT NULL;
