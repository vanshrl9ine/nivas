-- ---------------------------------------------------------------------------
-- V4 — the attributes buyers actually filter on, and a record of price changes.
--
-- Everything here exists to answer a question a buyer asks out loud and the
-- catalogue previously could not: "is it ready to move into", "do they accept
-- bachelors", "which way does it face", and "has this come down in price".
-- ---------------------------------------------------------------------------

-- ---------------------------------------------------------------------------
-- listing attributes
-- ---------------------------------------------------------------------------

ALTER TABLE properties
    -- READY_TO_MOVE | UNDER_CONSTRUCTION | NEW_LAUNCH.
    -- Defaulted rather than nullable: every existing row is by definition
    -- something a buyer can move into, and a null here would silently drop
    -- every legacy listing out of a possession filter.
    ADD COLUMN IF NOT EXISTS possession_status varchar(24) NOT NULL DEFAULT 'READY_TO_MOVE',

    -- ANY | FAMILY | BACHELORS | COMPANY. Rentals only, so genuinely nullable:
    -- a sale listing has no tenant.
    ADD COLUMN IF NOT EXISTS tenant_preference varchar(16),

    -- NORTH | NORTH_EAST | ... Nullable: plenty of sellers do not know or care,
    -- and inventing a direction would be worse than admitting the gap.
    ADD COLUMN IF NOT EXISTS facing varchar(16);

-- Possession is a high-selectivity filter on the write side too (the seller
-- dashboard groups by it), and the index is cheap.
CREATE INDEX IF NOT EXISTS ix_properties_possession
    ON properties (possession_status)
    WHERE status = 'ACTIVE';

-- ---------------------------------------------------------------------------
-- price history
--
-- Append-only. Nothing updates or deletes a row here: the point is to be able
-- to say "this was 45,000 three weeks ago", which is impossible if the record
-- is mutable.
-- ---------------------------------------------------------------------------

CREATE TABLE IF NOT EXISTS property_price_changes (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    property_id     uuid           NOT NULL REFERENCES properties (id) ON DELETE CASCADE,

    -- Both sides of the change, so a reader never has to join a row to its own
    -- predecessor to learn what happened.
    previous_price  numeric(14, 2),
    price           numeric(14, 2) NOT NULL,

    changed_at      timestamptz    NOT NULL DEFAULT now(),

    CONSTRAINT ck_price_change_positive CHECK (price >= 0)
);

-- The only access pattern: one listing's changes, newest first.
CREATE INDEX IF NOT EXISTS ix_price_changes_property
    ON property_price_changes (property_id, changed_at DESC);

COMMENT ON TABLE property_price_changes IS
    'Append-only log of listing price changes. Drives the "price reduced" badge '
    'and filter, and the seller''s price history chart.';

-- Seed the log with each listing''s current price, so a listing that never
-- changes price still has a baseline to compare against rather than looking
-- like it has no history at all.
INSERT INTO property_price_changes (property_id, previous_price, price, changed_at)
SELECT id, NULL, price, coalesce(published_at, created_at)
FROM properties
WHERE price IS NOT NULL
ON CONFLICT DO NOTHING;
