-- ---------------------------------------------------------------------------
-- Promotion counting (BE2-16; backlog §3.11, tech-design §A4.8).
--
-- Counts are kept per placement, day (IST) and channel and updated on write,
-- so a delivery report is always current. Nothing here identifies a person:
-- no IP, cookie or user id is stored with a count (PL-9). The page-view id is
-- a random value the browser makes per page view, kept 48 hours only to drop
-- repeats.
-- ---------------------------------------------------------------------------

-- One row per card per page view: the de-duplication key of the beacon.
CREATE TABLE promotion_seen (
    page_view_id uuid        NOT NULL,
    placement_id uuid        NOT NULL,
    slot         smallint    NOT NULL,
    type         varchar(12) NOT NULL,
    seen_at      timestamptz NOT NULL DEFAULT now(),

    PRIMARY KEY (page_view_id, placement_id, slot, type),
    CONSTRAINT ck_promotion_seen_type CHECK (type IN ('IMPRESSION', 'CLICK'))
);

CREATE INDEX ix_promotion_seen_purge ON promotion_seen (seen_at);

-- What a delivery report shows.
CREATE TABLE placement_daily (
    placement_id uuid       NOT NULL,
    day          date       NOT NULL,
    channel      varchar(8) NOT NULL,
    -- The promoted listing, for the "was it live that day" note.
    listing_id   uuid       NOT NULL,
    impressions  integer    NOT NULL DEFAULT 0,
    clicks       integer    NOT NULL DEFAULT 0,
    leads        integer    NOT NULL DEFAULT 0,

    PRIMARY KEY (placement_id, day, channel),
    CONSTRAINT ck_placement_daily_channel CHECK (channel IN ('WEB', 'INAPP', 'EMAIL')),
    CONSTRAINT ck_placement_daily_counts CHECK (impressions >= 0 AND clicks >= 0 AND leads >= 0)
);

-- Clicks as they were taken in, for "one click per token per 10 minutes"
-- (T-06) and for crediting a lead that arrives within 24 hours of the click
-- (DEC-31). The token is kept only as a SHA-256, never in clear.
CREATE TABLE promotion_clicks (
    id           bigserial PRIMARY KEY,
    token_hash   char(64)    NOT NULL,
    placement_id uuid        NOT NULL,
    listing_id   uuid        NOT NULL,
    channel      varchar(8)  NOT NULL,
    clicked_at   timestamptz NOT NULL DEFAULT now(),
    counted      boolean     NOT NULL
);

CREATE INDEX ix_promotion_clicks_token ON promotion_clicks (token_hash, clicked_at DESC);
CREATE INDEX ix_promotion_clicks_purge ON promotion_clicks (clicked_at);

-- PromotionEvents already counted (EMAIL impressions), by their dedupeKey, so a
-- redelivery is counted once.
CREATE TABLE promotion_event_keys (
    dedupe_key  varchar(200) PRIMARY KEY,
    received_at timestamptz  NOT NULL DEFAULT now()
);

CREATE INDEX ix_promotion_event_keys_purge ON promotion_event_keys (received_at);

-- Leads already credited to a placement, so a lead is credited once whatever
-- happens to its events afterwards.
CREATE TABLE promotion_leads (
    lead_id      uuid PRIMARY KEY,
    placement_id uuid        NOT NULL,
    day          date        NOT NULL,
    credited_at  timestamptz NOT NULL DEFAULT now()
);
