-- Saved-search alerts by email (BE3-10, F-17; F-22 city-only searches).
--
-- * alert_frequency gains OFF, which replaces NONE (the same meaning: saved,
--   never alerts). The API still reads "NONE" from older clients.
-- * email_alerts / in_app_alerts: the channels an alert goes out on. Both
--   default on, which is what "alerts" meant before (in-app) plus the email
--   F-17 adds.
-- * listing_ref.ref: the listing's public reference, so alert emails can link
--   to /properties/{ref} (DEC-16) without asking listing-service.

UPDATE saved_searches SET alert_frequency = 'OFF' WHERE alert_frequency = 'NONE';
ALTER TABLE saved_searches DROP CONSTRAINT ck_saved_searches_freq;
ALTER TABLE saved_searches ADD CONSTRAINT ck_saved_searches_freq
    CHECK (alert_frequency IN ('OFF', 'INSTANT', 'DAILY', 'WEEKLY'));
ALTER TABLE saved_searches ALTER COLUMN alert_frequency SET DEFAULT 'OFF';

ALTER TABLE saved_searches ADD COLUMN email_alerts  boolean NOT NULL DEFAULT true;
ALTER TABLE saved_searches ADD COLUMN in_app_alerts boolean NOT NULL DEFAULT true;

ALTER TABLE listing_ref ADD COLUMN ref varchar(32);

-- The due index named NONE in its predicate.
DROP INDEX ix_saved_searches_due;
CREATE INDEX ix_saved_searches_due ON saved_searches (alert_frequency, last_alerted_at)
    WHERE alert_frequency <> 'OFF';
