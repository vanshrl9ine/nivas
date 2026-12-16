-- ---------------------------------------------------------------------------
-- Notification preferences (BE3-17, F-32, backlog §3.16)
-- ---------------------------------------------------------------------------
-- One row per user and category the user has changed; a missing row means the
-- defaults (ALERTS and LISTING_UPDATES on, TIPS_AND_OFFERS off, WhatsApp off).
-- TRANSACTIONAL and SECURITY are never stored: they cannot be switched off.
-- sms is NULL where SMS is not used for the category at launch.
CREATE TABLE notification_preferences (
    user_id               uuid        NOT NULL,
    category              varchar(24) NOT NULL,
    email                 boolean     NOT NULL,
    in_app                boolean     NOT NULL,
    sms                   boolean,
    whatsapp              boolean     NOT NULL DEFAULT false,
    -- When WhatsApp was last turned on: the consent record (BE3-20 sends only then).
    whatsapp_opted_in_at  timestamptz,
    updated_at            timestamptz NOT NULL DEFAULT now(),

    PRIMARY KEY (user_id, category),
    CONSTRAINT ck_notification_preferences_category
        CHECK (category IN ('ALERTS', 'LISTING_UPDATES', 'TIPS_AND_OFFERS'))
);

-- A delivery the recipient's preferences turned off is kept, so "why didn't I
-- get it" has an answer, but never sent.
ALTER TABLE notification_deliveries DROP CONSTRAINT ck_notification_deliveries_status;
ALTER TABLE notification_deliveries ADD CONSTRAINT ck_notification_deliveries_status
    CHECK (status IN ('QUEUED', 'SENT', 'FAILED', 'DEAD', 'SKIPPED'));
