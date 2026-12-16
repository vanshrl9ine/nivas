-- What the SMS provider said about a delivery (BE3-07).
--
-- provider_message_id: the vendor's id, kept so a support query can be matched
-- against the vendor's own log. provider_status: the latest status the vendor
-- reported through the signed delivery-status callback (or "submitted" when it
-- took the message). Both stay null for channels without a vendor status.
--
-- Version plan for this service (be3): V2 here; V3 notification preferences
-- (BE3-17); V4 WhatsApp opt-ins (BE3-20). Each lands as its ticket merges, in
-- order, so no database ever sees a gap.

ALTER TABLE notification_deliveries
    ADD COLUMN provider_message_id varchar(100),
    ADD COLUMN provider_status     varchar(32),
    ADD COLUMN provider_status_at  timestamptz;
