-- Reports from visitors about a listing (F-24, BE1-11, DEC-15).
--
-- A report may be anonymous. reporter_user_id is set for a signed-in reporter,
-- reporter_key is the optional random id the browser keeps (T-19); either one
-- stops the same person reporting the same listing twice within 7 days. No IP
-- address or other contact data is stored.
--
-- reporter_phone_verified is taken from the seller_profiles replica when the
-- report is made: only distinct signed-in reporters with a verified phone count
-- towards hiding a listing automatically; the rest only raise its place in the
-- moderation queue (BE1-15).
CREATE TABLE listing_reports (
    id                      uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    property_id             uuid         NOT NULL REFERENCES properties (id) ON DELETE CASCADE,
    reason                  varchar(32)  NOT NULL,
    details                 varchar(500),
    reporter_user_id        uuid,
    reporter_key            uuid,
    reporter_phone_verified boolean      NOT NULL DEFAULT false,
    status                  varchar(16)  NOT NULL DEFAULT 'OPEN',
    created_at              timestamptz  NOT NULL DEFAULT now(),
    resolved_at             timestamptz,

    CONSTRAINT ck_listing_reports_reason CHECK (reason IN ('ALREADY_GONE', 'WRONG_PRICE',
        'WRONG_PHOTOS_OR_LOCATION', 'AGENT_AS_OWNER', 'FRAUD_ADVANCE_PAYMENT', 'OFFENSIVE', 'OTHER')),
    CONSTRAINT ck_listing_reports_status CHECK (status IN ('OPEN', 'ACTIONED', 'DISMISSED')),
    CONSTRAINT ck_listing_reports_verified CHECK (NOT reporter_phone_verified OR reporter_user_id IS NOT NULL)
);

CREATE INDEX ix_listing_reports_property ON listing_reports (property_id, created_at);
CREATE INDEX ix_listing_reports_status ON listing_reports (status, created_at);

-- Set when reports hid the listing; only a moderator's decision clears it.
ALTER TABLE properties ADD COLUMN held_for_review_at timestamptz;
