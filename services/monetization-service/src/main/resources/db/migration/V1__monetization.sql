-- ---------------------------------------------------------------------------
-- monetization-service schema.
--
-- Carved out of the monolith's V3 (billing + placements) and V5 (scope keys
-- and new surfaces), folded into one baseline. The differences are deliberate:
--   * user_id and property_id are plain uuid columns. Users live in
--     identity-service's database and listings in listing-service's; a foreign
--     key across a service boundary is impossible, and the token already proves
--     who the caller is.
--   * listing_ref is a narrow replica of nivas.listing.v1 — just what checkout
--     (ownership, default scope) and serving (status) need.
--   * invoices, invoice_counters, coupons and coupon_redemptions are new.
--   * The analytics table from V3 (property_view_daily) belongs to
--     analytics-service and is not here.
--
-- Money rules that apply throughout:
--   * Amounts are in the smallest currency unit (paise), as bigint. Payment
--     providers work in minor units, and a rounding difference between us and
--     them is a reconciliation problem nobody wants.
--   * Anything a webhook can touch is idempotent by a unique key, because
--     webhook delivery is at-least-once.
-- ---------------------------------------------------------------------------

-- Needed for the placement exclusion constraint: it mixes equality on scalar
-- columns with overlap on a range, and plain btree cannot do that.
CREATE EXTENSION IF NOT EXISTS btree_gist;

-- ---------------------------------------------------------------------------
-- placement_surfaces -- the inventory that exists to be sold
-- ---------------------------------------------------------------------------
-- Capacity is the number of slots on a surface. It is reference data rather
-- than a constant in code because it is a commercial decision: widening the
-- city hero from one slot to three is a pricing change, not a deploy.

CREATE TABLE placement_surfaces (
    code          varchar(32) PRIMARY KEY,
    name          varchar(80) NOT NULL,
    -- What the surface's inventory is partitioned by: NONE (one national
    -- pool), CITY or LOCALITY. Replaced the monolith's city_scoped boolean,
    -- which could not express locality inventory.
    scope_type    varchar(16) NOT NULL DEFAULT 'CITY',
    capacity      smallint    NOT NULL,
    description   varchar(300),

    CONSTRAINT ck_placement_surfaces_capacity CHECK (capacity > 0),
    CONSTRAINT ck_placement_surfaces_scope CHECK (scope_type IN ('NONE', 'CITY', 'LOCALITY'))
);

INSERT INTO placement_surfaces (code, name, scope_type, capacity, description) VALUES
    ('CITY_HOME_HERO',      'City home hero',      'CITY', 1,
     'The single banner slot at the top of a city home page. An audience maximizer takes this.'),
    ('CITY_HOME_FEATURED',  'City home featured',  'CITY', 6,
     'The featured listing rail on a city home page.'),
    ('NATIONAL_HOME_HERO',  'National home hero',  'NONE', 3,
     'The rotating hero on the all-India home page.'),
    ('SEARCH_TOP',          'Top of search',       'CITY', 3,
     'Promoted results above organic search hits.'),
    ('LOCALITY_TOP',        'Top of a locality',   'LOCALITY', 2,
     'Above organic results for one locality. Far cheaper than a whole city and '
     'far better targeted — most buyers search two or three localities, not a city.'),
    ('SIMILAR_RAIL',        'Similar-homes rail',  'CITY', 2,
     'A slot in the "similar homes" rail on other listings in the same city. '
     'Reaches a buyer who is already looking at a comparable home.'),
    ('SEARCH_SIDEBAR',      'Search sidebar',      'CITY', 1,
     'A single panel beside search results for a city.'),
    ('ALERT_EMAIL',         'Saved-search alert',  'NONE', 1,
     'One featured listing inside saved-search alert emails. The highest-intent '
     'audience on the platform: people who asked to be told when something new appears.');

-- ---------------------------------------------------------------------------
-- packages -- what is for sale
-- ---------------------------------------------------------------------------

CREATE TABLE packages (
    id                uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    code              varchar(48)  NOT NULL,
    name              varchar(80)  NOT NULL,
    description       varchar(400),

    -- LISTING            grants the right to have listings live at all
    -- BOOST              buys placement slots on a surface
    -- AUDIENCE_MAXIMIZER buys every slot on a city home page, exclusively
    package_type      varchar(24)  NOT NULL,

    -- GST-inclusive. See invoices for how it is split.
    price_paise       bigint       NOT NULL,
    currency          varchar(3)   NOT NULL DEFAULT 'INR',
    duration_days     integer      NOT NULL,

    -- LISTING entitlements. Placement entitlements live in package_surfaces,
    -- because a package can span more than one surface — an audience maximizer
    -- takes the hero *and* every featured slot.
    listing_quota     integer,
    auto_verify       boolean      NOT NULL DEFAULT false,

    sort_order        smallint     NOT NULL DEFAULT 0,
    active            boolean      NOT NULL DEFAULT true,
    created_at        timestamptz  NOT NULL DEFAULT now(),
    updated_at        timestamptz  NOT NULL DEFAULT now(),

    CONSTRAINT uq_packages_code UNIQUE (code),
    CONSTRAINT ck_packages_type CHECK (package_type IN ('LISTING', 'BOOST', 'AUDIENCE_MAXIMIZER')),
    CONSTRAINT ck_packages_price CHECK (price_paise >= 0),
    CONSTRAINT ck_packages_duration CHECK (duration_days > 0),
    -- Each type must carry the fields its own kind needs, and nothing is
    -- allowed to be half-configured.
    CONSTRAINT ck_packages_listing_fields CHECK (
        package_type <> 'LISTING' OR (listing_quota IS NOT NULL AND listing_quota > 0)),
    -- A free package must actually be free.
    CONSTRAINT ck_packages_free CHECK (code <> 'FREE_LISTING' OR price_paise = 0)
);

CREATE INDEX ix_packages_active ON packages (package_type, sort_order) WHERE active;

-- ---------------------------------------------------------------------------
-- package_surfaces -- how much inventory a package buys, and where
-- ---------------------------------------------------------------------------
-- One row per surface a package books slots on. A boost buys one slot on one
-- surface; an audience maximizer buys the hero *and* the whole featured rail,
-- which is exactly what makes it a takeover rather than a big boost.

CREATE TABLE package_surfaces (
    package_id uuid        NOT NULL REFERENCES packages (id) ON DELETE CASCADE,
    surface    varchar(32) NOT NULL REFERENCES placement_surfaces (code),
    slot_count smallint    NOT NULL,

    PRIMARY KEY (package_id, surface),
    CONSTRAINT ck_package_surfaces_slots CHECK (slot_count > 0)
);

-- ---------------------------------------------------------------------------
-- coupons -- discounts, redeemed atomically
-- ---------------------------------------------------------------------------

CREATE TABLE coupons (
    id                uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    -- Stored uppercase; codes are typed by people and compared exactly.
    code              varchar(32)  NOT NULL,
    description       varchar(200),

    -- Exactly one of the two. A coupon that is "10% or ₹500, whichever is
    -- more" is two coupons.
    percent_off       smallint,
    amount_off_paise  bigint,

    -- Null means unlimited.
    max_redemptions   integer,
    per_user_limit    integer,
    redeemed_count    integer      NOT NULL DEFAULT 0,

    valid_from        timestamptz  NOT NULL DEFAULT now(),
    valid_until       timestamptz,
    active            boolean      NOT NULL DEFAULT true,

    created_at        timestamptz  NOT NULL DEFAULT now(),
    updated_at        timestamptz  NOT NULL DEFAULT now(),
    version           bigint       NOT NULL DEFAULT 0,

    CONSTRAINT uq_coupons_code UNIQUE (code),
    CONSTRAINT ck_coupons_code_upper CHECK (code = upper(code)),
    CONSTRAINT ck_coupons_one_discount CHECK (
        (percent_off IS NULL) <> (amount_off_paise IS NULL)),
    CONSTRAINT ck_coupons_percent CHECK (percent_off IS NULL OR percent_off BETWEEN 1 AND 100),
    CONSTRAINT ck_coupons_amount CHECK (amount_off_paise IS NULL OR amount_off_paise > 0),
    CONSTRAINT ck_coupons_limits CHECK (
        (max_redemptions IS NULL OR max_redemptions > 0)
        AND (per_user_limit IS NULL OR per_user_limit > 0)),
    CONSTRAINT ck_coupons_window CHECK (valid_until IS NULL OR valid_until > valid_from),
    -- The backstop. Redemption is a conditional UPDATE that cannot overshoot,
    -- but if some future code path increments naively, the database still
    -- refuses to hand out a sixth use of a five-use coupon.
    CONSTRAINT ck_coupons_not_over_redeemed CHECK (
        redeemed_count >= 0 AND (max_redemptions IS NULL OR redeemed_count <= max_redemptions))
);

-- Which packages a coupon applies to. No rows means every paid package.
CREATE TABLE coupon_packages (
    coupon_id    uuid        NOT NULL REFERENCES coupons (id) ON DELETE CASCADE,
    package_code varchar(48) NOT NULL REFERENCES packages (code),
    PRIMARY KEY (coupon_id, package_code)
);

-- ---------------------------------------------------------------------------
-- subscriptions -- the right to have listings live
-- ---------------------------------------------------------------------------

CREATE TABLE subscriptions (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id     uuid        NOT NULL,
    package_id  uuid        NOT NULL REFERENCES packages (id),
    status      varchar(16) NOT NULL DEFAULT 'ACTIVE',
    started_at  timestamptz NOT NULL DEFAULT now(),
    expires_at  timestamptz,
    order_id    uuid,
    created_at  timestamptz NOT NULL DEFAULT now(),
    updated_at  timestamptz NOT NULL DEFAULT now(),
    version     bigint      NOT NULL DEFAULT 0,

    CONSTRAINT ck_subscriptions_status CHECK (status IN ('ACTIVE', 'EXPIRED', 'CANCELLED')),
    CONSTRAINT ck_subscriptions_period CHECK (expires_at IS NULL OR expires_at > started_at)
);

-- At most one active subscription per user, enforced by the database. Two
-- concurrent payments must not both succeed in granting a plan.
CREATE UNIQUE INDEX uq_subscriptions_one_active ON subscriptions (user_id)
    WHERE status = 'ACTIVE';
CREATE INDEX ix_subscriptions_expiry ON subscriptions (expires_at)
    WHERE status = 'ACTIVE' AND expires_at IS NOT NULL;

-- ---------------------------------------------------------------------------
-- orders -- an intent to pay, and its outcome
-- ---------------------------------------------------------------------------

CREATE TABLE orders (
    id                 uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id            uuid         NOT NULL,
    package_id         uuid         NOT NULL REFERENCES packages (id),
    -- Which listing the purchase is for. Null for a pure LISTING subscription.
    property_id        uuid,
    -- What a placement was bought for: a city, a locality slug. Null for
    -- national surfaces.
    city               varchar(80),

    -- amount_paise is what is charged: list price minus the coupon discount.
    -- All three are kept so an invoice can show the discount line and a
    -- dispute can be settled from the row alone.
    list_price_paise   bigint       NOT NULL,
    discount_paise     bigint       NOT NULL DEFAULT 0,
    amount_paise       bigint       NOT NULL,
    currency           varchar(3)   NOT NULL DEFAULT 'INR',
    coupon_id          uuid         REFERENCES coupons (id),
    coupon_code        varchar(32),
    -- The buyer's state for GST place of supply. Null means "same as ours".
    buyer_state        varchar(80),
    status             varchar(16)  NOT NULL DEFAULT 'CREATED',

    gateway            varchar(24)  NOT NULL,
    gateway_order_id   varchar(120),
    gateway_payment_id varchar(120),
    failure_reason     varchar(400),

    paid_at            timestamptz,
    created_at         timestamptz  NOT NULL DEFAULT now(),
    updated_at         timestamptz  NOT NULL DEFAULT now(),
    version            bigint       NOT NULL DEFAULT 0,

    CONSTRAINT ck_orders_status CHECK (status IN ('CREATED', 'PAID', 'FAILED', 'REFUNDED')),
    CONSTRAINT ck_orders_amount CHECK (amount_paise > 0),
    CONSTRAINT ck_orders_discount CHECK (
        discount_paise >= 0 AND amount_paise = list_price_paise - discount_paise),
    -- A paid order must record what paid it: makes reconciliation possible, and
    -- catches any code path marking an order paid without evidence.
    CONSTRAINT ck_orders_paid_has_payment CHECK (
        status <> 'PAID' OR (gateway_payment_id IS NOT NULL AND paid_at IS NOT NULL))
);

CREATE UNIQUE INDEX uq_orders_gateway_order ON orders (gateway, gateway_order_id)
    WHERE gateway_order_id IS NOT NULL;
CREATE INDEX ix_orders_user ON orders (user_id, created_at DESC);
CREATE INDEX ix_orders_pending ON orders (created_at) WHERE status = 'CREATED';

ALTER TABLE subscriptions
    ADD CONSTRAINT fk_subscriptions_order FOREIGN KEY (order_id) REFERENCES orders (id);

-- ---------------------------------------------------------------------------
-- coupon_redemptions -- one row per order that used a coupon
-- ---------------------------------------------------------------------------
-- Written in the same transaction as the counter increment on coupons. Deleted
-- (and the counter decremented) when the order fails or is abandoned, so an
-- unpaid checkout does not burn a limited coupon.

CREATE TABLE coupon_redemptions (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    coupon_id   uuid        NOT NULL REFERENCES coupons (id),
    user_id     uuid        NOT NULL,
    order_id    uuid        NOT NULL REFERENCES orders (id),
    redeemed_at timestamptz NOT NULL DEFAULT now(),

    CONSTRAINT uq_coupon_redemptions_order UNIQUE (order_id)
);

CREATE INDEX ix_coupon_redemptions_user ON coupon_redemptions (coupon_id, user_id);

-- ---------------------------------------------------------------------------
-- invoice_counters / invoices -- gapless numbering per financial year
-- ---------------------------------------------------------------------------
-- GST rules require invoice serial numbers to be consecutive within a
-- financial year. A Postgres SEQUENCE cannot give that: nextval() is not
-- transactional, so every rolled-back payment transaction burns a number and
-- leaves a gap, and a sequence would also need resetting every 1 April. A
-- counter row per financial year, locked with SELECT ... FOR UPDATE and
-- incremented in the same transaction that writes the invoice, commits or rolls
-- back together with it: no gaps, no duplicates. The cost is that invoice
-- issue serialises per year, for the length of one short transaction.

CREATE TABLE invoice_counters (
    financial_year varchar(7) PRIMARY KEY,   -- e.g. 2026-27
    last_number    bigint     NOT NULL DEFAULT 0,

    CONSTRAINT ck_invoice_counters_number CHECK (last_number >= 0)
);

CREATE TABLE invoices (
    id                uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    order_id          uuid         NOT NULL REFERENCES orders (id),
    user_id           uuid         NOT NULL,
    invoice_number    varchar(32)  NOT NULL,
    financial_year    varchar(7)   NOT NULL,
    sequence_number   bigint       NOT NULL,
    issued_at         timestamptz  NOT NULL,

    package_code      varchar(48)  NOT NULL,
    package_name      varchar(80)  NOT NULL,
    currency          varchar(3)   NOT NULL,
    list_price_paise  bigint       NOT NULL,
    discount_paise    bigint       NOT NULL,
    coupon_code       varchar(32),

    -- total = taxable + cgst + sgst + igst, to the paisa. Prices are
    -- GST-inclusive, so the tax is carved out of the total, never added on.
    total_paise       bigint       NOT NULL,
    taxable_paise     bigint       NOT NULL,
    cgst_paise        bigint       NOT NULL DEFAULT 0,
    sgst_paise        bigint       NOT NULL DEFAULT 0,
    igst_paise        bigint       NOT NULL DEFAULT 0,
    gst_rate_percent  smallint     NOT NULL,
    supply_type       varchar(8)   NOT NULL,   -- INTRA (CGST+SGST) or INTER (IGST)
    seller_state      varchar(80)  NOT NULL,
    place_of_supply   varchar(80)  NOT NULL,

    created_at        timestamptz  NOT NULL DEFAULT now(),

    CONSTRAINT uq_invoices_order UNIQUE (order_id),
    CONSTRAINT uq_invoices_number UNIQUE (invoice_number),
    CONSTRAINT uq_invoices_sequence UNIQUE (financial_year, sequence_number),
    CONSTRAINT ck_invoices_sum CHECK (
        total_paise = taxable_paise + cgst_paise + sgst_paise + igst_paise),
    CONSTRAINT ck_invoices_supply CHECK (
        (supply_type = 'INTRA' AND igst_paise = 0)
        OR (supply_type = 'INTER' AND cgst_paise = 0 AND sgst_paise = 0))
);

CREATE INDEX ix_invoices_user ON invoices (user_id, issued_at DESC);

-- ---------------------------------------------------------------------------
-- payment_events -- every webhook received, verbatim
-- ---------------------------------------------------------------------------

CREATE TABLE payment_events (
    id               bigint GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
    gateway          varchar(24)  NOT NULL,
    event_id         varchar(120) NOT NULL,
    event_type       varchar(64)  NOT NULL,
    order_id         uuid REFERENCES orders (id) ON DELETE SET NULL,
    payload          jsonb        NOT NULL,
    signature_valid  boolean      NOT NULL,
    processed        boolean      NOT NULL DEFAULT false,
    processing_error text,
    received_at      timestamptz  NOT NULL DEFAULT now(),

    -- The provider's event id. This unique constraint is what makes a
    -- re-delivered webhook a no-op instead of a double fulfilment.
    CONSTRAINT uq_payment_events_id UNIQUE (gateway, event_id)
);

CREATE INDEX ix_payment_events_order ON payment_events (order_id, received_at DESC);

-- ---------------------------------------------------------------------------
-- placements -- a listing occupying a slot, for a period
-- ---------------------------------------------------------------------------
-- One row per slot per booking. An audience maximizer does not get a special
-- flag: it simply books every slot on the surface, which is what "takeover"
-- means. That keeps exclusivity and ordinary boosts under one rule.

CREATE TABLE placements (
    id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    -- A listing id from listing-service; no foreign key across the boundary.
    property_id  uuid        NOT NULL,
    order_id     uuid        REFERENCES orders (id) ON DELETE SET NULL,
    package_id   uuid        NOT NULL REFERENCES packages (id),

    surface      varchar(32) NOT NULL REFERENCES placement_surfaces (code),
    -- What this surface is partitioned by: a lowercased city, a locality slug,
    -- or the empty string for national surfaces. Never null: the exclusion
    -- constraint compares with =, and NULL is never equal to NULL, which would
    -- silently let every national booking overlap every other one.
    scope_key    varchar(80) NOT NULL DEFAULT '',
    slot_index   smallint    NOT NULL,

    starts_on    date        NOT NULL,
    ends_on      date        NOT NULL,
    -- Generated from the two dates rather than written directly, so an ORM can
    -- insert a row with ordinary columns while the exclusion constraint still
    -- gets a real range to work with.
    --
    -- Half-open [start, end): a booking ending on the 5th and one starting on
    -- the 5th do not overlap, which is what a seller expects.
    period       daterange   GENERATED ALWAYS AS (daterange(starts_on, ends_on, '[)')) STORED,
    status       varchar(16) NOT NULL DEFAULT 'ACTIVE',

    created_at   timestamptz NOT NULL DEFAULT now(),
    updated_at   timestamptz NOT NULL DEFAULT now(),
    version      bigint      NOT NULL DEFAULT 0,

    CONSTRAINT ck_placements_status CHECK (status IN ('ACTIVE', 'CANCELLED', 'EXPIRED')),
    CONSTRAINT ck_placements_slot CHECK (slot_index >= 0),
    CONSTRAINT ck_placements_period CHECK (ends_on > starts_on),

    -- The heart of the inventory model: the same slot on the same surface in
    -- the same scope cannot be sold twice for overlapping dates.
    --
    -- Enforced here rather than by a check-then-insert in the service, because
    -- that check is a race — two buyers hitting checkout at the same moment
    -- would both read "free" and both write. The database rejects the second.
    CONSTRAINT ex_placements_no_double_booking EXCLUDE USING gist (
        surface WITH =,
        scope_key WITH =,
        slot_index WITH =,
        period WITH &&
    ) WHERE (status = 'ACTIVE')
);

CREATE INDEX ix_placements_lookup ON placements (surface, scope_key, period)
    WHERE status = 'ACTIVE';
CREATE INDEX ix_placements_property ON placements (property_id, status);
CREATE INDEX ix_placements_order ON placements (order_id);

-- ---------------------------------------------------------------------------
-- listing_ref -- the slice of nivas.listing.v1 this service needs
-- ---------------------------------------------------------------------------
-- Ownership (only an owner may promote a listing), the default scope of a
-- booking (city, locality slug), and status (a placement on a listing that is
-- not ACTIVE is never served). Newest snapshot version wins.

CREATE TABLE listing_ref (
    id             uuid PRIMARY KEY,
    owner_id       uuid         NOT NULL,
    status         varchar(20)  NOT NULL,
    title          varchar(180),
    city           varchar(80),
    state          varchar(80),
    locality_id    uuid,
    locality_slug  varchar(160),
    source_version bigint       NOT NULL,
    updated_at     timestamptz  NOT NULL DEFAULT now()
);

CREATE INDEX ix_listing_ref_owner ON listing_ref (owner_id, status);

-- ---------------------------------------------------------------------------
-- seed: the packages
-- ---------------------------------------------------------------------------
-- Reference data, so it belongs in a migration. Prices are illustrative and
-- GST-inclusive.

INSERT INTO packages (code, name, description, package_type, price_paise, duration_days,
                      listing_quota, auto_verify, sort_order) VALUES
    ('FREE_LISTING',      'Free listing',
     'One live listing, so you can try the platform before paying for it.',
     'LISTING', 0, 365, 1, false, 0),

    ('LISTING_5',         'Listing pack (5)',
     'Five live listings and a verified badge.',
     'LISTING', 99900, 90, 5, true, 1),

    ('LISTING_25',        'Listing pack (25)',
     'Twenty-five live listings for a working agent.',
     'LISTING', 349900, 90, 25, true, 2),

    ('BOOST_SEARCH',      'Boost in search',
     'Your listing appears above organic results for its city.',
     'BOOST', 49900, 30, NULL, false, 10),

    ('BOOST_CITY_HOME',   'Feature on the city home page',
     'A slot in the featured rail on your city home page.',
     'BOOST', 79900, 30, NULL, false, 11),

    ('AUDIENCE_MAXIMIZER','Audience Maximizer',
     'Your listing takes over the entire home page for a city: the hero banner and every featured slot, exclusively, for the whole period.',
     'AUDIENCE_MAXIMIZER', 2499900, 14, NULL, true, 20),

    ('BOOST_LOCALITY', 'Locality spotlight',
     'Sit above organic results in one locality for 30 days.',
     'BOOST', 29900, 30, NULL, false, 25),

    ('CONQUEST', 'Similar-homes placement',
     'Appear in the similar-homes rail on comparable listings across the city.',
     'BOOST', 149900, 30, NULL, false, 35),

    ('SEARCH_SPOTLIGHT', 'Search sidebar',
     'The sidebar panel next to every search result page for a city.',
     'BOOST', 199900, 30, NULL, false, 45),

    ('ALERT_SPONSOR', 'Alert sponsorship',
     'Featured inside saved-search alert emails for 30 days, nationwide.',
     'BOOST', 399900, 30, NULL, false, 55);

-- How much inventory each package buys.
--
-- The audience maximizer is the interesting row: it books the hero *and* all
-- six featured slots, which is what turns it from a large boost into an
-- exclusive takeover. Nothing in the code special-cases it — the exclusion
-- constraint on placements does the rest, because once all the slots are taken
-- there is nothing left to sell.
INSERT INTO package_surfaces (package_id, surface, slot_count)
SELECT p.id, s.surface, s.slot_count
FROM packages p
JOIN (VALUES
    ('BOOST_SEARCH',       'SEARCH_TOP',         1::smallint),
    ('BOOST_CITY_HOME',    'CITY_HOME_FEATURED', 1::smallint),
    ('AUDIENCE_MAXIMIZER', 'CITY_HOME_HERO',     1::smallint),
    ('AUDIENCE_MAXIMIZER', 'CITY_HOME_FEATURED', 6::smallint),
    ('BOOST_LOCALITY',     'LOCALITY_TOP',       1::smallint),
    ('CONQUEST',           'SIMILAR_RAIL',       1::smallint),
    ('SEARCH_SPOTLIGHT',   'SEARCH_SIDEBAR',     1::smallint),
    ('ALERT_SPONSOR',      'ALERT_EMAIL',        1::smallint)
) AS s(package_code, surface, slot_count) ON s.package_code = p.code;
