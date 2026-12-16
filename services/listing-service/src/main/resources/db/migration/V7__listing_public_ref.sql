-- A listing's public identity, and when it closed.
--
-- public_ref: the permanent 8-character reference in every web URL
-- (/properties/{slug}-{ref}). Random, from the Crockford base32 alphabet in
-- lower case, so it cannot be guessed or enumerated and reads aloud without
-- i/l/o/u confusion. Nullable for now: rows created before this migration get
-- theirs from the V7_1 backfill (BE1-03), which then sets NOT NULL.
--
-- listing_no: a dense, never-reused sequence number. Not public; it gives the
-- sitemap stable shards that do not move when a listing closes.
--
-- closed_at: when the listing last left the market (SOLD, RENTED, ARCHIVED,
-- EXPIRED). A closed page answers 410 and drops out of the sitemap from then.
--
-- seller_profiles.seller_type: OWNER or AGENT as buyers see it, kept apart from
-- the replicated role so an account promoted to ADMIN keeps the seller type it
-- had (an ADMIN seller type is never shown).

ALTER TABLE properties
    ADD COLUMN public_ref varchar(8),
    ADD COLUMN listing_no bigint GENERATED ALWAYS AS IDENTITY,
    ADD COLUMN closed_at  timestamptz,
    ADD CONSTRAINT uq_properties_public_ref UNIQUE (public_ref),
    ADD CONSTRAINT uq_properties_listing_no UNIQUE (listing_no),
    ADD CONSTRAINT ck_properties_public_ref CHECK (public_ref ~ '^[0-9abcdefghjkmnpqrstvwxyz]{8}$');

ALTER TABLE seller_profiles
    ADD COLUMN seller_type varchar(8),
    ADD CONSTRAINT ck_seller_profiles_seller_type CHECK (seller_type IN ('OWNER', 'AGENT'));

UPDATE seller_profiles
SET seller_type = CASE WHEN role = 'AGENT' THEN 'AGENT' ELSE 'OWNER' END;
