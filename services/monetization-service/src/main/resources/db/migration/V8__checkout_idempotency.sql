-- ---------------------------------------------------------------------------
-- Checkout honours Idempotency-Key (BE2-08, §3.14): the same key from the same
-- buyer is the same order, however many times or however concurrently it is
-- sent. Checkout serialises on the key with an advisory lock; the unique index
-- is the backstop.
-- ---------------------------------------------------------------------------

ALTER TABLE orders ADD COLUMN idempotency_key varchar(80);

CREATE UNIQUE INDEX uq_orders_idempotency_key ON orders (user_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;
