-- Sponsored homes in alerts (BE3-11, F-07): the same promoted listing is shown
-- to a seeker at most once per 24 hours (tech-design A4.2, ALERT_EMAIL row).
-- One row per sponsored alert; rows older than 48 hours are purged hourly, so
-- the table only ever holds the last two days. Ids only.

CREATE TABLE alert_sponsor_exposures (
    id          bigserial    PRIMARY KEY,
    user_id     uuid         NOT NULL,
    listing_id  uuid         NOT NULL,
    exposed_at  timestamptz  NOT NULL DEFAULT now()
);

CREATE INDEX ix_alert_sponsor_exposures_user ON alert_sponsor_exposures (user_id, listing_id, exposed_at DESC);
CREATE INDEX ix_alert_sponsor_exposures_age ON alert_sponsor_exposures (exposed_at);
