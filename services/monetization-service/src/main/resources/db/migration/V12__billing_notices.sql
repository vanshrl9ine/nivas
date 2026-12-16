-- ---------------------------------------------------------------------------
-- Billing lifecycle notices (BE2-22, F-32).
--
-- One row per notice this service has asked notification-service to send,
-- keyed by what it is about, e.g. 'boost_started:<placement id>' or
-- 'plan_expiring:<subscription id>:<expires_at>'. The row and the outbox
-- record commit together, so a notice is requested once however many times
-- (or on however many replicas) the job that finds it runs. The same key is
-- the notification's dedupe key.
--
-- listing_ref keeps the listing's public ref, for the notices' links.
-- ---------------------------------------------------------------------------

CREATE TABLE billing_notices (
    notice_key  varchar(160) PRIMARY KEY,
    template    varchar(48)  NOT NULL,
    user_id     uuid         NOT NULL,
    sent_at     timestamptz  NOT NULL DEFAULT now()
);

CREATE INDEX ix_billing_notices_user ON billing_notices (user_id, sent_at);

ALTER TABLE listing_ref ADD COLUMN ref varchar(32);
