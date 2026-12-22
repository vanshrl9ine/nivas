-- DeliveryRetentionJob deletes deliveries older than 24 months, a batch at a
-- time: each batch finds its oldest rows by this.
CREATE INDEX ix_notification_deliveries_created ON notification_deliveries (created_at);
