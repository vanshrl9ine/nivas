-- ---------------------------------------------------------------------------
-- listing-service schema.
--
-- Carved out of the monolith's V1 and V4. The differences are deliberate:
--   * properties.owner_id has no foreign key. Users live in identity-service's
--     database; an FK across a service boundary is impossible, and pretending
--     otherwise (a copied users table) would just be a second source of truth.
--   * seller_profiles and seller_entitlements are read-only replicas, filled by
--     Kafka consumers, so publishing and rendering a listing never call another
--     service.
--   * EXPIRED status plus expires_at / refreshed_at / closed_reason support the
--     listing lifecycle (expiry, "still available", one-click repost).
--
-- Conventions as before: varchar + CHECK instead of native enums, money as
-- numeric, timestamptz everywhere, a version column on mutable aggregates.
-- ---------------------------------------------------------------------------

CREATE EXTENSION IF NOT EXISTS pg_trgm;

CREATE TABLE localities (
    id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    slug       varchar(160) NOT NULL,
    name       varchar(120) NOT NULL,
    city       varchar(80)  NOT NULL,
    state      varchar(80)  NOT NULL,
    latitude   double precision,
    longitude  double precision,
    parent_id  uuid REFERENCES localities (id) ON DELETE SET NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),

    CONSTRAINT uq_localities_slug UNIQUE (slug),
    CONSTRAINT ck_localities_lat CHECK (latitude IS NULL OR latitude BETWEEN -90 AND 90),
    CONSTRAINT ck_localities_lon CHECK (longitude IS NULL OR longitude BETWEEN -180 AND 180)
);

CREATE INDEX ix_localities_city ON localities (city);
CREATE INDEX ix_localities_parent ON localities (parent_id);
CREATE INDEX ix_localities_name_trgm ON localities USING gin (name gin_trgm_ops);

CREATE TABLE properties (
    id                  uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    owner_id            uuid         NOT NULL,
    locality_id         uuid         REFERENCES localities (id) ON DELETE SET NULL,

    title               varchar(180) NOT NULL,
    description         text,
    listing_type        varchar(16)  NOT NULL,
    property_type       varchar(24)  NOT NULL,
    status              varchar(20)  NOT NULL DEFAULT 'DRAFT',

    bedrooms            smallint,
    bathrooms           smallint,
    balconies           smallint,
    furnishing          varchar(16),
    carpet_area_sqft    integer,
    built_up_area_sqft  integer,
    floor_number        smallint,
    total_floors        smallint,
    age_years           smallint,

    price               numeric(14, 2) NOT NULL,
    maintenance_monthly numeric(12, 2),
    security_deposit    numeric(14, 2),
    price_negotiable    boolean      NOT NULL DEFAULT false,
    available_from      date,

    address_line        varchar(255),
    city                varchar(80)  NOT NULL,
    state               varchar(80)  NOT NULL,
    pincode             varchar(12),
    latitude            double precision,
    longitude           double precision,

    rera_id             varchar(64),
    possession_status   varchar(24)  NOT NULL DEFAULT 'READY_TO_MOVE',
    tenant_preference   varchar(16),
    facing              varchar(16),
    verified            boolean      NOT NULL DEFAULT false,
    verified_at         timestamptz,

    -- Approximate, flushed down from Redis: a ranking signal, not an invoice.
    view_count          bigint       NOT NULL DEFAULT 0,

    published_at        timestamptz,
    expires_at          timestamptz,
    refreshed_at        timestamptz,
    closed_reason       varchar(32),
    created_at          timestamptz  NOT NULL DEFAULT now(),
    updated_at          timestamptz  NOT NULL DEFAULT now(),
    version             bigint       NOT NULL DEFAULT 0,

    CONSTRAINT ck_properties_listing_type CHECK (listing_type IN ('SALE', 'RENT')),
    CONSTRAINT ck_properties_type CHECK (property_type IN
        ('APARTMENT', 'INDEPENDENT_HOUSE', 'VILLA', 'PLOT', 'STUDIO', 'PENTHOUSE', 'OFFICE', 'SHOP')),
    CONSTRAINT ck_properties_status CHECK (status IN
        ('DRAFT', 'PENDING_REVIEW', 'ACTIVE', 'SOLD', 'RENTED', 'ARCHIVED', 'EXPIRED')),
    CONSTRAINT ck_properties_furnishing CHECK (furnishing IS NULL OR furnishing IN
        ('UNFURNISHED', 'SEMI_FURNISHED', 'FULLY_FURNISHED')),
    CONSTRAINT ck_properties_possession CHECK (possession_status IN
        ('READY_TO_MOVE', 'UNDER_CONSTRUCTION', 'NEW_LAUNCH')),
    CONSTRAINT ck_properties_price CHECK (price > 0),
    CONSTRAINT ck_properties_areas CHECK (
        (carpet_area_sqft IS NULL OR carpet_area_sqft > 0) AND
        (built_up_area_sqft IS NULL OR built_up_area_sqft > 0)),
    CONSTRAINT ck_properties_lat CHECK (latitude IS NULL OR latitude BETWEEN -90 AND 90),
    CONSTRAINT ck_properties_lon CHECK (longitude IS NULL OR longitude BETWEEN -180 AND 180),
    CONSTRAINT ck_properties_floors CHECK (
        floor_number IS NULL OR total_floors IS NULL OR floor_number <= total_floors),
    CONSTRAINT ck_properties_published CHECK (status <> 'ACTIVE' OR published_at IS NOT NULL)
);

CREATE INDEX ix_properties_owner ON properties (owner_id, status);
CREATE INDEX ix_properties_locality ON properties (locality_id) WHERE status = 'ACTIVE';
CREATE INDEX ix_properties_city_status ON properties (city, status);
CREATE INDEX ix_properties_updated_at ON properties (updated_at);
-- The expiry job's only query; partial so it stays small as history grows.
CREATE INDEX ix_properties_expiry ON properties (expires_at) WHERE status = 'ACTIVE';

CREATE TABLE property_amenities (
    property_id uuid        NOT NULL REFERENCES properties (id) ON DELETE CASCADE,
    amenity     varchar(32) NOT NULL,
    PRIMARY KEY (property_id, amenity)
);

CREATE TABLE property_images (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    property_id uuid        NOT NULL REFERENCES properties (id) ON DELETE CASCADE,
    url         text        NOT NULL,
    caption     varchar(180),
    position    smallint    NOT NULL DEFAULT 0,
    width       integer,
    height      integer,
    created_at  timestamptz NOT NULL DEFAULT now(),

    CONSTRAINT uq_property_images_position UNIQUE (property_id, position)
);

CREATE INDEX ix_property_images_property ON property_images (property_id);

-- Append-only. Both sides of each change, so nothing joins a row to its predecessor.
CREATE TABLE property_price_changes (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    property_id     uuid           NOT NULL REFERENCES properties (id) ON DELETE CASCADE,
    previous_price  numeric(14, 2),
    price           numeric(14, 2) NOT NULL,
    changed_at      timestamptz    NOT NULL DEFAULT now(),
    CONSTRAINT ck_price_change_positive CHECK (price >= 0)
);

CREATE INDEX ix_price_changes_property ON property_price_changes (property_id, changed_at DESC);

-- ---------------------------------------------------------------------------
-- Replicas. Written only by consumers; each row remembers the version or
-- timestamp it came from so an out-of-order redelivery cannot roll it back.
-- ---------------------------------------------------------------------------

CREATE TABLE seller_profiles (
    user_id        uuid PRIMARY KEY,
    full_name      varchar(120),
    phone          varchar(20),
    role           varchar(16) NOT NULL,
    source_version bigint      NOT NULL,
    updated_at     timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE seller_entitlements (
    user_id       uuid PRIMARY KEY,
    package_code  varchar(48) NOT NULL,
    listing_limit integer     NOT NULL,
    auto_verify   boolean     NOT NULL DEFAULT false,
    valid_until   timestamptz,
    as_of         timestamptz NOT NULL
);
