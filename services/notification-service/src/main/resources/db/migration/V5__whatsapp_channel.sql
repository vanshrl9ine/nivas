-- ---------------------------------------------------------------------------
-- WhatsApp as a delivery channel (BE3-20, tech-design §A5.5)
-- ---------------------------------------------------------------------------
-- Deliveries may now be on WHATSAPP (8 characters: fits the column). The
-- opt-in itself is already stored by V4 (notification_preferences.whatsapp and
-- whatsapp_opted_in_at).
ALTER TABLE notification_deliveries DROP CONSTRAINT ck_notification_deliveries_channel;
ALTER TABLE notification_deliveries ADD CONSTRAINT ck_notification_deliveries_channel
    CHECK (channel IN ('SMS', 'EMAIL', 'PUSH', 'IN_APP', 'WHATSAPP'));

-- WhatsApp's status webhook names the message, not our delivery: look it up by
-- the provider's message id.
CREATE INDEX ix_notification_deliveries_provider_message
    ON notification_deliveries (provider_message_id)
    WHERE provider_message_id IS NOT NULL;
