-- ---------------------------------------------------------------------------
-- Lead source, verified flag and promotion token (BE3-09, F-08, F-28).
-- ---------------------------------------------------------------------------
-- `source` used to be a free-text label the client sent ("WEB"). It becomes
-- what kind of lead this is, set by lead-service only: ENQUIRY or
-- CONTACT_REVEAL. The old label is kept as `client_label`.
ALTER TABLE leads RENAME COLUMN source TO client_label;

ALTER TABLE leads
    ADD COLUMN source          varchar(16) NOT NULL DEFAULT 'ENQUIRY',
    -- The lead's phone was OTP-verified (always for a reveal; for enquiries with F-28).
    ADD COLUMN phone_verified  boolean     NOT NULL DEFAULT false,
    -- Opaque, forwarded uninterpreted in LeadEvent for attribution (analytics checks it).
    ADD COLUMN promotion_token varchar(512),
    ADD CONSTRAINT ck_leads_source CHECK (source IN ('ENQUIRY', 'CONTACT_REVEAL'));

-- Reveal leads written before this migration (BE3-03) carried the marker in the label.
UPDATE leads SET source = 'CONTACT_REVEAL', phone_verified = true WHERE client_label = 'CONTACT_REVEAL';
