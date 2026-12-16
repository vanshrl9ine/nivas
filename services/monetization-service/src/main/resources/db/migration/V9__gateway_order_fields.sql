-- ---------------------------------------------------------------------------
-- Order lifecycle for a real provider (BE2-19, tech-design §A5.3, §3.14):
-- PENDING -> PAID | FAILED | EXPIRED | CANCELLED, plus the refund states.
--
-- CREATED is renamed PENDING, the name the contract and the web use. An order
-- is PENDING until its expires_at (checkout time + NIVAS_ORDER_PENDING_TTL,
-- fixed when it is created so a later TTL change does not move it); then it is
-- EXPIRED. A buyer may CANCEL a pending order. A capture that arrives for an
-- EXPIRED or CANCELLED order is refunded automatically (REFUND_DUE ->
-- REFUNDED). The backlog planned this file as V7; V7 and V8 went to BE2-04 and
-- BE2-08 first (DEC-55).
-- ---------------------------------------------------------------------------

ALTER TABLE orders DROP CONSTRAINT ck_orders_status;

UPDATE orders SET status = 'PENDING' WHERE status = 'CREATED';

ALTER TABLE orders ALTER COLUMN status SET DEFAULT 'PENDING';
ALTER TABLE orders ADD CONSTRAINT ck_orders_status
    CHECK (status IN ('PENDING', 'PAID', 'FAILED', 'EXPIRED', 'CANCELLED', 'REFUND_DUE', 'REFUNDED'));

DROP INDEX ix_orders_pending;
CREATE INDEX ix_orders_pending ON orders (created_at) WHERE status = 'PENDING';

ALTER TABLE orders ADD COLUMN expires_at timestamptz;
UPDATE orders SET expires_at = created_at + interval '30 minutes' WHERE expires_at IS NULL;
ALTER TABLE orders ALTER COLUMN expires_at SET NOT NULL;

-- The order a retry was made from, so the order history can show the chain.
ALTER TABLE orders ADD COLUMN retry_of uuid REFERENCES orders (id);
