-- ---------------------------------------------------------------------------
-- V6 — the buyer's own list, and what it is actually like to live somewhere.
-- ---------------------------------------------------------------------------

-- ---------------------------------------------------------------------------
-- shortlists
--
-- Deliberately Postgres and not Redis, unlike recently-viewed. A shortlist is
-- something a buyer curates over weeks and expects to still be there; losing it
-- to an eviction would be a support ticket. Recently-viewed is disposable by
-- definition, so that one lives in Redis.
-- ---------------------------------------------------------------------------

CREATE TABLE IF NOT EXISTS shortlists (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id     uuid        NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    property_id uuid        NOT NULL REFERENCES properties (id) ON DELETE CASCADE,

    -- "north-facing, near mum's place". The reason a listing was saved is the
    -- thing a buyer forgets first when comparing twelve of them a fortnight later.
    note        varchar(280),

    created_at  timestamptz NOT NULL DEFAULT now(),

    -- Saving twice is not an error, it is the same save. The unique constraint
    -- makes the endpoint idempotent without the service having to check first.
    CONSTRAINT uq_shortlist_user_property UNIQUE (user_id, property_id)
);

CREATE INDEX IF NOT EXISTS ix_shortlists_user
    ON shortlists (user_id, created_at DESC);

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

CREATE TABLE IF NOT EXISTS locality_reviews (
    id            uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    locality_id   uuid        NOT NULL REFERENCES localities (id) ON DELETE CASCADE,
    user_id       uuid        NOT NULL REFERENCES users (id) ON DELETE CASCADE,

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

CREATE INDEX IF NOT EXISTS ix_locality_reviews_locality
    ON locality_reviews (locality_id, created_at DESC);

COMMENT ON TABLE locality_reviews IS
    'Resident reviews of a neighbourhood. Attached to the locality rather than a '
    'listing: nobody can review a home they have not lived in, and listing-level '
    'reviews reward whoever is paying for placement.';
