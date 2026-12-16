-- An event id is "seen" only once a delivery with a valid signature has been
-- recorded. Before this, a forged or unsigned delivery took the
-- (gateway, event_id) key first, and the provider's genuine delivery was then
-- dropped as a replay, so the order was never fulfilled (API-3).
--
-- Rejected deliveries are still recorded verbatim, as many as arrive; they
-- simply do not reserve the id.
ALTER TABLE payment_events DROP CONSTRAINT uq_payment_events_id;
CREATE UNIQUE INDEX uq_payment_events_id ON payment_events (gateway, event_id) WHERE signature_valid;
CREATE INDEX ix_payment_events_event_id ON payment_events (gateway, event_id);
