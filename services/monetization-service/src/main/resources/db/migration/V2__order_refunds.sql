-- A paid order whose inventory sold while the buyer was paying is refunded,
-- not left looking like a sale (see OrderService.owesRefund).
--
-- REFUND_DUE is the state in between: the money is owed and recorded as owed
-- in the same transaction that discovered it, before the provider is asked. If
-- the provider cannot be reached, the order stays here and a job retries.

ALTER TABLE orders DROP CONSTRAINT ck_orders_status;
ALTER TABLE orders ADD CONSTRAINT ck_orders_status
    CHECK (status IN ('CREATED', 'PAID', 'FAILED', 'REFUND_DUE', 'REFUNDED'));

ALTER TABLE orders ADD COLUMN gateway_refund_id varchar(120);
ALTER TABLE orders ADD COLUMN refunded_at       timestamptz;

-- A refund is confirmed by the provider or it is not confirmed.
ALTER TABLE orders ADD CONSTRAINT ck_orders_refund_confirmed CHECK (
    status <> 'REFUNDED' OR (gateway_refund_id IS NOT NULL AND refunded_at IS NOT NULL));

CREATE INDEX ix_orders_refund_due ON orders (updated_at) WHERE status = 'REFUND_DUE';
