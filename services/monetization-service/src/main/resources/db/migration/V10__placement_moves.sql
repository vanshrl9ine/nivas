-- ---------------------------------------------------------------------------
-- Boost management (BE2-20, F-09): a seller can move a running placement to
-- another of their live listings in the same scope, or end it early.
--
-- A move does not rewrite the placement. The original row becomes MOVED on
-- moved_on (the first day it no longer runs) and a new ACTIVE row takes the
-- same order, package, surface, scope and slot from that day to the same end,
-- pointing back through moved_from. So what each listing delivered stays
-- attributable to the placement id that was served (impression tokens and
-- the delivery report key on it), and the slot never leaves the market: the
-- MOVED row is outside the exclusion constraint (ACTIVE only), and the new row
-- takes the slot in the same transaction.
--
-- Ending early is a release (V7) with reason OWNER_ENDED, credited the same
-- way. The credit note of a moved placement is worked out from the row the
-- order first booked (the one with no moved_from).
--
-- Thresholds and preview text need what kind of home the listing is, so the
-- listing replica gains listing type, property type and bedrooms. Rows already
-- held fill in with the listing's next snapshot; until then the preview says
-- "your home".
-- ---------------------------------------------------------------------------

ALTER TABLE placements DROP CONSTRAINT ck_placements_status;
ALTER TABLE placements ADD CONSTRAINT ck_placements_status
    CHECK (status IN ('ACTIVE', 'CANCELLED', 'EXPIRED', 'RELEASED', 'MOVED'));

ALTER TABLE placements ADD COLUMN moved_on   date;
ALTER TABLE placements ADD COLUMN moved_from uuid REFERENCES placements (id);

ALTER TABLE placements ADD CONSTRAINT ck_placements_moved CHECK ((status = 'MOVED') = (moved_on IS NOT NULL));

-- A placement is moved on once: the row it moved to is the one that can move next.
CREATE UNIQUE INDEX uq_placements_moved_from ON placements (moved_from) WHERE moved_from IS NOT NULL;

ALTER TABLE placements DROP CONSTRAINT ck_placements_release_reason;
ALTER TABLE placements ADD CONSTRAINT ck_placements_release_reason CHECK (
    release_reason IS NULL OR release_reason IN ('LISTING_CLOSED', 'ADMIN_CANCELLED', 'OWNER_ENDED'));

ALTER TABLE listing_ref ADD COLUMN listing_type  varchar(10);
ALTER TABLE listing_ref ADD COLUMN property_type varchar(24);
ALTER TABLE listing_ref ADD COLUMN bedrooms      smallint;
