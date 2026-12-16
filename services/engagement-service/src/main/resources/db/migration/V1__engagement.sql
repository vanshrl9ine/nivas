-- ---------------------------------------------------------------------------
-- engagement-service schema.
--
-- Carved out of the monolith's V1 (saved_searches) and V6 (shortlists,
-- locality_reviews). The differences are deliberate:
--   * user_id, property_id and locality_id have no foreign keys. Users live in
--     identity-service's database and listings/localities in listing-service's;
--     an FK across a service boundary is impossible, and ON DELETE CASCADE is
--     replaced by rendering a vanished listing as "no longer available".
--   * listing_ref and reviewer_names are read-only replicas fed by Kafka, so a
--     shortlist or a review page renders without calling another service.
-- ---------------------------------------------------------------------------

-- ---------------------------------------------------------------------------
-- listing_ref -- the narrow listing replica (from nivas.listing.v1)
--
-- Only what a shortlist card, a comparison row or an alert matcher reads. The
-- newest snapshot version wins, so out-of-order delivery converges.
-- ---------------------------------------------------------------------------
CREATE TABLE listing_ref (
    id                  uuid PRIMARY KEY,
    version             bigint       NOT NULL,
    status              varchar(20)  NOT NULL,

    title               varchar(180),
    listing_type        varchar(16),
    property_type       varchar(24),
    possession_status   varchar(24),
    tenant_preference   varchar(16),
    facing              varchar(16),
    furnishing          varchar(16),
    -- Comma-separated enum names; only ever read back whole, by the matcher.
    amenities           varchar(1000),

    bedrooms            smallint,
    bathrooms           smallint,
    balconies           smallint,
    floor_number        smallint,
    total_floors        smallint,
    age_years           smallint,
    area_sqft           integer,

    price               numeric(14, 2),
    price_per_sqft      numeric(14, 2),
    price_drop_percent  numeric(6, 2),
    maintenance_monthly numeric(12, 2),
    price_negotiable    boolean      NOT NULL DEFAULT false,

    locality_id         uuid,
    locality_slug       varchar(160),
    locality_name       varchar(120),
    city                varchar(80),
    latitude            double precision,
    longitude           double precision,

    rera_id             varchar(64),
    verified            boolean      NOT NULL DEFAULT false,
    image_count         integer      NOT NULL DEFAULT 0,
    cover_image_url     varchar(1000),
    view_count          bigint       NOT NULL DEFAULT 0,

    available_from      date,
    published_at        timestamptz,
    -- Set the first time this replica sees the listing ACTIVE and never
    -- cleared: an instant alert is about a listing going live, not about the
    -- tenth edit of one that already is.
    first_seen_active_at timestamptz,
    replicated_at       timestamptz  NOT NULL DEFAULT now()
);

-- The locality page's fallback listing rail when search-service is down.
CREATE INDEX ix_listing_ref_locality ON listing_ref (locality_id, published_at DESC)
    WHERE status = 'ACTIVE';

-- ---------------------------------------------------------------------------
-- reviewer_names -- first names of users (from nivas.user.v1)
--
-- A review shows its author's first name only. That is the one thing this
-- service needs to know about a user, so it is the only thing it stores.
-- ---------------------------------------------------------------------------
CREATE TABLE reviewer_names (
    user_id    uuid PRIMARY KEY,
    first_name varchar(80),
    version    bigint      NOT NULL DEFAULT 0,
    updated_at timestamptz NOT NULL DEFAULT now()
);

-- ---------------------------------------------------------------------------
-- shortlists
--
-- Deliberately Postgres and not Redis, unlike recently-viewed. A shortlist is
-- something a buyer curates over weeks and expects to still be there; losing it
-- to an eviction would be a support ticket. Recently-viewed is disposable by
-- definition, so that one lives in Redis.
-- ---------------------------------------------------------------------------
CREATE TABLE shortlists (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id     uuid        NOT NULL,
    property_id uuid        NOT NULL,

    -- "north-facing, near mum's place". The reason a listing was saved is the
    -- thing a buyer forgets first when comparing twelve of them a fortnight later.
    note        varchar(280),

    created_at  timestamptz NOT NULL DEFAULT now(),

    -- Saving twice is not an error, it is the same save. The unique constraint
    -- makes the endpoint idempotent without the service having to check first.
    CONSTRAINT uq_shortlist_user_property UNIQUE (user_id, property_id)
);

CREATE INDEX ix_shortlists_user ON shortlists (user_id, created_at DESC);

-- ---------------------------------------------------------------------------
-- saved_searches -- a stored filter set, optionally alerting
-- ---------------------------------------------------------------------------
CREATE TABLE saved_searches (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id         uuid         NOT NULL,
    name            varchar(120) NOT NULL,
    -- The search criteria verbatim, so replaying an alert uses the exact same
    -- query the user built. jsonb (not json) so we can index into it — which the
    -- instant-alert path now does, to narrow candidates by city.
    criteria        jsonb        NOT NULL,
    alert_frequency varchar(16)  NOT NULL DEFAULT 'NONE',
    last_alerted_at timestamptz,
    created_at      timestamptz  NOT NULL DEFAULT now(),
    updated_at      timestamptz  NOT NULL DEFAULT now(),
    version         bigint       NOT NULL DEFAULT 0,

    CONSTRAINT uq_saved_searches_name UNIQUE (user_id, name),
    CONSTRAINT ck_saved_searches_freq CHECK (alert_frequency IN ('NONE', 'INSTANT', 'DAILY', 'WEEKLY'))
);

CREATE INDEX ix_saved_searches_due ON saved_searches (alert_frequency, last_alerted_at)
    WHERE alert_frequency <> 'NONE';

-- Instant-alert candidates for one city, without parsing every row's criteria.
CREATE INDEX ix_saved_searches_instant_city ON saved_searches (lower(btrim(criteria ->> 'city')))
    WHERE alert_frequency = 'INSTANT';

-- ---------------------------------------------------------------------------
-- locality reviews
--
-- Reviews attach to a *locality*, not to a listing. Nobody can honestly review a
-- flat they have never lived in, and a five-star review on a listing is an
-- invitation to fraud that directly benefits the seller paying for placement.
-- What a buyer genuinely wants to know — is it safe at night, can I get to work,
-- is there water in April — is a property of the neighbourhood, and the people
-- who can answer it are the ones who live there.
-- ---------------------------------------------------------------------------
CREATE TABLE locality_reviews (
    id            uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    locality_id   uuid        NOT NULL,
    user_id       uuid        NOT NULL,

    -- Overall, plus the five axes people actually argue about. Sub-ratings are
    -- nullable: someone who commutes by car has no opinion on the metro, and
    -- forcing a number would poison the average with a guess.
    rating        smallint    NOT NULL CHECK (rating BETWEEN 1 AND 5),
    safety        smallint    CHECK (safety            BETWEEN 1 AND 5),
    connectivity  smallint    CHECK (connectivity      BETWEEN 1 AND 5),
    amenities     smallint    CHECK (amenities         BETWEEN 1 AND 5),
    greenery      smallint    CHECK (greenery          BETWEEN 1 AND 5),
    value_for_money smallint  CHECK (value_for_money   BETWEEN 1 AND 5),

    title         varchar(120),
    body          varchar(4000),

    -- How long they have lived there. A three-year resident and someone who
    -- visited once are not equally informative, and saying so is more honest
    -- than silently weighting them.
    years_lived   smallint    CHECK (years_lived >= 0),

    created_at    timestamptz NOT NULL DEFAULT now(),
    updated_at    timestamptz NOT NULL DEFAULT now(),

    -- One review per person per locality. Without this, the cheapest way to move
    -- an average is to post the same opinion twenty times.
    CONSTRAINT uq_review_locality_user UNIQUE (locality_id, user_id)
);

CREATE INDEX ix_locality_reviews_locality ON locality_reviews (locality_id, created_at DESC);

COMMENT ON TABLE locality_reviews IS
    'Resident reviews of a neighbourhood. Attached to the locality rather than a '
    'listing: nobody can review a home they have not lived in, and listing-level '
    'reviews reward whoever is paying for placement.';
