-- ---------------------------------------------------------------------------
-- contact_reveals -- who has seen which seller's number (BE3-03, DEC-01)
-- ---------------------------------------------------------------------------
-- One row per (user, listing). A repeat reveal within 30 days of revealed_at
-- is free: no quota, no new lead. After 30 days the same row is moved forward
-- and a new lead is created. The unique key makes "first reveal" a single
-- atomic upsert, so two concurrent clicks cannot both create a lead.
CREATE TABLE contact_reveals (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id     uuid        NOT NULL,
    listing_id  uuid        NOT NULL REFERENCES listing_ref (id),
    -- The lead the latest counted reveal created.
    lead_id     uuid        REFERENCES leads (id) ON DELETE SET NULL,
    revealed_at timestamptz NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now(),

    CONSTRAINT uq_contact_reveals_user_listing UNIQUE (user_id, listing_id)
);

-- "My reveals" (BE3-14), newest first.
CREATE INDEX ix_contact_reveals_user ON contact_reveals (user_id, revealed_at DESC);

-- A reveal lead is built from the account, and phone-only accounts have no email.
ALTER TABLE leads ALTER COLUMN email DROP NOT NULL;

-- The seller type the listing was published under (ListingSnapshot.sellerType),
-- shown on the reveal card. NULL until the listing's next event carries it.
ALTER TABLE listing_ref ADD COLUMN seller_type varchar(16);
