-- ---------------------------------------------------------------------------
-- Server-side GA4 listing_published (BE1-20, F-36), built by be2.
--
-- Numbered 13.1 so it sorts after be1's V10..V13 (round2/be1) whichever
-- branch is merged first, without taking a number be1 may use next.
--
-- A row is written at create time only while NIVAS_GA_MP_ENABLED is on and the
-- request carried a consented GA client id: GA's random cookie id, not a
-- person's identifier, sent nowhere but GA. The sender posts one event when
-- the listing is first published (properties.published_at is set) and stamps
-- sent_at; it gives up after three attempts.
-- ---------------------------------------------------------------------------

CREATE TABLE ga_listing_published (
    listing_id  uuid PRIMARY KEY REFERENCES properties (id) ON DELETE CASCADE,
    client_id   varchar(64)  NOT NULL,
    attempts    smallint     NOT NULL DEFAULT 0,
    created_at  timestamptz  NOT NULL DEFAULT now(),
    sent_at     timestamptz,
    gave_up_at  timestamptz
);

CREATE INDEX ix_ga_listing_published_unsent ON ga_listing_published (created_at)
    WHERE sent_at IS NULL AND gave_up_at IS NULL;
