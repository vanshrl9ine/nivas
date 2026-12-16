-- One row per "your listing expires soon" reminder sent, keyed by the expiry it
-- was about (PM-11). A refresh moves expires_at, so the next period gets its own
-- reminder; the same period never gets two, however often the job runs.
CREATE TABLE listing_expiry_reminders (
    property_id uuid        NOT NULL REFERENCES properties (id) ON DELETE CASCADE,
    expires_at  timestamptz NOT NULL,
    reminded_at timestamptz NOT NULL DEFAULT now(),

    CONSTRAINT pk_listing_expiry_reminders PRIMARY KEY (property_id, expires_at)
);
