-- Moderation (F-25 listing part, BE1-15, DEC-08).
--
-- listing_flags: why a listing is in a moderation queue other than REPORTS.
-- NEW_SELLER is raised when a seller publishes for the first time (the listing
-- stays live); automated publish checks (BE1-18) add their own codes. A flag
-- is acknowledged when a moderator has looked, and resolved by a decision.
CREATE TABLE listing_flags (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    property_id     uuid         NOT NULL REFERENCES properties (id) ON DELETE CASCADE,
    code            varchar(32)  NOT NULL,
    detail          varchar(240),
    created_at      timestamptz  NOT NULL DEFAULT now(),
    acknowledged_at timestamptz,
    resolved_at     timestamptz
);

CREATE INDEX ix_listing_flags_open ON listing_flags (code, created_at) WHERE resolved_at IS NULL;
CREATE INDEX ix_listing_flags_property ON listing_flags (property_id);
-- One open NEW_SELLER flag per listing, however often it is published.
CREATE UNIQUE INDEX uq_listing_flags_new_seller ON listing_flags (property_id)
    WHERE code = 'NEW_SELLER';

-- Every moderator action, written in the same transaction as the action.
CREATE TABLE moderation_audit (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    property_id uuid         NOT NULL REFERENCES properties (id) ON DELETE CASCADE,
    admin_id    uuid         NOT NULL,
    action      varchar(16)  NOT NULL,
    reason_code varchar(32),
    note        varchar(1000),
    at          timestamptz  NOT NULL DEFAULT now(),

    CONSTRAINT ck_moderation_audit_action CHECK (action IN ('ACKNOWLEDGE', 'TAKEDOWN', 'RESTORE', 'DISMISS'))
);

CREATE INDEX ix_moderation_audit_property ON moderation_audit (property_id, at);

ALTER TABLE properties
    ADD COLUMN takedown_reason varchar(32),
    ADD CONSTRAINT ck_properties_takedown_reason CHECK (takedown_reason IN ('FRAUD', 'MISLEADING', 'DUPLICATE',
        'PROHIBITED_CONTENT', 'AGENT_AS_OWNER', 'LEGAL_REQUEST', 'OTHER'));

ALTER TABLE listing_reports ADD COLUMN acknowledged_at timestamptz;
