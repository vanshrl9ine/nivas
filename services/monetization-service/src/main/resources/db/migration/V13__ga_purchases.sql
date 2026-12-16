-- ---------------------------------------------------------------------------
-- Server-side GA4 purchase (BE2-26, F-36).
--
-- orders.ga_client_id is the GA client id the web sent at checkout, only when
-- the buyer had consented to analytics; it is GA's random cookie id, not a
-- person's identifier, and it is sent nowhere but GA.
--
-- ga_purchases holds one purchase event per paid order, written in the
-- payment's transaction only while NIVAS_GA_MP_ENABLED is on. The sender
-- posts unsent rows and stamps sent_at, so a replayed webhook (which never
-- writes a second row) sends nothing more.
-- ---------------------------------------------------------------------------

ALTER TABLE orders ADD COLUMN ga_client_id varchar(64);

CREATE TABLE ga_purchases (
    order_id    uuid PRIMARY KEY REFERENCES orders (id),
    client_id   varchar(64)  NOT NULL,
    payload     text         NOT NULL,
    attempts    smallint     NOT NULL DEFAULT 0,
    created_at  timestamptz  NOT NULL DEFAULT now(),
    sent_at     timestamptz,
    gave_up_at  timestamptz
);

CREATE INDEX ix_ga_purchases_unsent ON ga_purchases (created_at) WHERE sent_at IS NULL AND gave_up_at IS NULL;
