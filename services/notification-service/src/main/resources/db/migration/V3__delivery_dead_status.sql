-- ---------------------------------------------------------------------------
-- DEAD deliveries (BE3-08, tech-design A5.1)
-- ---------------------------------------------------------------------------
-- A delivery that failed on every attempt (transient errors, retries used up)
-- is DEAD, apart from FAILED, which is now only "refused, retrying cannot
-- help" or "failed, retry scheduled". Counted by
-- notifications_dead_lettered_total{channel}.
ALTER TABLE notification_deliveries DROP CONSTRAINT ck_notification_deliveries_status;
ALTER TABLE notification_deliveries ADD CONSTRAINT ck_notification_deliveries_status
    CHECK (status IN ('QUEUED', 'SENT', 'FAILED', 'DEAD'));
