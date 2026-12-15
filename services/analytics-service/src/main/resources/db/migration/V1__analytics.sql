-- ---------------------------------------------------------------------------
-- analytics-service schema.
--
-- The monolith answered dashboard questions by joining properties, leads and
-- property_view_daily in one query. Those tables now live in three other
-- databases, so analytics keeps its own read model, filled only from events:
--
--   nivas.listing.v1        -> listing_facts         (newest snapshot wins)
--   nivas.listing-views.v1  -> listing_view_daily    (one counter row per day)
--   nivas.lead.v1           -> lead_facts            (one row per enquiry)
--                              listing_lead_daily    (one counter row per day)
--
-- Nothing here has a foreign key to anything else. Events for one listing can
-- arrive in any order across topics -- a view before the listing's first
-- snapshot is normal after a consumer restart -- and a constraint would turn
-- that ordinary race into a poison message.
--
-- owner_id is copied onto every row (views and leads carry it in their
-- payloads) so owner-scoped dashboard queries never depend on the snapshot
-- having arrived first. A listing's owner never changes, so the copy cannot
-- drift.
-- ---------------------------------------------------------------------------

-- ---------------------------------------------------------------------------
-- listing_facts -- the narrow slice of ListingSnapshot the dashboards need
-- ---------------------------------------------------------------------------
CREATE TABLE listing_facts (
    listing_id         uuid PRIMARY KEY,
    owner_id           uuid          NOT NULL,
    status             varchar(20)   NOT NULL,
    title              varchar(180),
    listing_type       varchar(16),
    property_type      varchar(24),
    bedrooms           smallint,
    city               varchar(80),
    locality_id        uuid,
    locality_name      varchar(120),
    area_sqft          integer,
    price              numeric(14, 2),
    price_per_sqft     numeric(12, 2),
    quality_score      integer       NOT NULL DEFAULT 0,
    verified           boolean       NOT NULL DEFAULT false,
    -- listing-service's running total as of this snapshot. It lags between
    -- edits; the daily table below is fresh but only covers what this service
    -- has seen. Dashboards show the larger of the two.
    view_count         bigint        NOT NULL DEFAULT 0,
    published_at       timestamptz,
    listing_created_at timestamptz,
    -- The snapshot's committed row version. An upsert only applies a strictly
    -- newer version, so out-of-order delivery converges on the latest state.
    version            bigint        NOT NULL,
    updated_at         timestamptz   NOT NULL DEFAULT now()
);

CREATE INDEX ix_listing_facts_owner ON listing_facts (owner_id, status);

-- The comparable-set lookups behind price position, the price estimate and
-- the market comparison. Partial on ACTIVE because only live listings are the
-- market a seller is competing with.
CREATE INDEX ix_listing_facts_comparable_city
    ON listing_facts (lower(city), listing_type, property_type, bedrooms)
    WHERE status = 'ACTIVE';
CREATE INDEX ix_listing_facts_comparable_locality
    ON listing_facts (locality_id, listing_type, property_type, bedrooms)
    WHERE status = 'ACTIVE';

-- ---------------------------------------------------------------------------
-- listing_view_daily -- the time series behind the seller dashboard
-- ---------------------------------------------------------------------------
-- Taken over from the monolith's property_view_daily. One row per listing per
-- day, incremented per ListingViewed event; the inbox makes a redelivered
-- event a no-op rather than a second view.
CREATE TABLE listing_view_daily (
    listing_id uuid    NOT NULL,
    day        date    NOT NULL,
    owner_id   uuid    NOT NULL,
    views      integer NOT NULL DEFAULT 0,

    PRIMARY KEY (listing_id, day),
    CONSTRAINT ck_listing_view_daily_views CHECK (views >= 0)
);

CREATE INDEX ix_listing_view_daily_owner ON listing_view_daily (owner_id, day);

-- ---------------------------------------------------------------------------
-- lead_facts -- one row per enquiry, without any of the buyer's details
-- ---------------------------------------------------------------------------
CREATE TABLE lead_facts (
    lead_id            uuid PRIMARY KEY,
    listing_id         uuid        NOT NULL,
    owner_id           uuid        NOT NULL,
    status             varchar(24) NOT NULL,
    created_at         timestamptz NOT NULL,
    -- When the seller first moved the lead out of NEW. Set once and never
    -- cleared: a lead re-opened later was still answered at that time.
    first_responded_at timestamptz,
    -- occurredAt of the event that last changed status, so a late, older
    -- lead.updated cannot roll the status backwards.
    last_event_at      timestamptz NOT NULL
);

CREATE INDEX ix_lead_facts_listing ON lead_facts (listing_id, created_at);
CREATE INDEX ix_lead_facts_owner ON lead_facts (owner_id, created_at);

-- ---------------------------------------------------------------------------
-- listing_lead_daily -- enquiries per listing per day, for the funnel
-- ---------------------------------------------------------------------------
-- Incremented only when a lead is seen for the first time (its lead_facts row
-- is inserted), whichever lead event that happens to be, so a lead.updated
-- that overtakes its lead.created still counts exactly once.
CREATE TABLE listing_lead_daily (
    listing_id uuid    NOT NULL,
    day        date    NOT NULL,
    owner_id   uuid    NOT NULL,
    leads      integer NOT NULL DEFAULT 0,

    PRIMARY KEY (listing_id, day),
    CONSTRAINT ck_listing_lead_daily_leads CHECK (leads >= 0)
);

CREATE INDEX ix_listing_lead_daily_owner ON listing_lead_daily (owner_id, day);
