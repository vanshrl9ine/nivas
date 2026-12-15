-- ---------------------------------------------------------------------------
-- lead-service schema.
--
-- Carved out of the monolith's V1 `leads` table. The differences are deliberate:
--   * property_id became listing_id and points at listing_ref, a local replica
--     fed by nivas.listing.v1, not at a properties table in another database.
--     The FK is fine because both tables live here.
--   * seeker_id has no foreign key: users live in identity-service.
--   * dedupe_key + the 24h natural-key window, the CRM columns
--     (first_responded_at, follow_up_at) and lead_notes are new.
--
-- Conventions as in the monolith: varchar + CHECK instead of native enums,
-- timestamptz everywhere, a version column on mutable aggregates.
-- ---------------------------------------------------------------------------

CREATE EXTENSION IF NOT EXISTS citext;

-- ---------------------------------------------------------------------------
-- listing_ref -- the narrow listing replica (ADR 0008, rule 1)
-- ---------------------------------------------------------------------------
-- Only what lead capture and the seller inbox need: who owns it, what to call
-- it, and whether it may be enquired about. `version` is the listing row's
-- committed version; writes only ever move it forward.
CREATE TABLE listing_ref (
    id         uuid PRIMARY KEY,
    owner_id   uuid         NOT NULL,
    title      varchar(180) NOT NULL,
    city       varchar(80),
    status     varchar(20)  NOT NULL,
    version    bigint       NOT NULL,
    updated_at timestamptz  NOT NULL DEFAULT now()
);

CREATE INDEX ix_listing_ref_owner ON listing_ref (owner_id);

-- ---------------------------------------------------------------------------
-- leads
-- ---------------------------------------------------------------------------
CREATE TABLE leads (
    id                    uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    listing_id            uuid         NOT NULL REFERENCES listing_ref (id),
    seeker_id             uuid,
    name                  varchar(120) NOT NULL,
    email                 citext       NOT NULL,
    phone                 varchar(20)  NOT NULL,
    message               varchar(1000),
    status                varchar(16)  NOT NULL DEFAULT 'NEW',
    source                varchar(32)  NOT NULL DEFAULT 'WEB',
    -- Client-supplied key that makes lead submission safely retryable.
    idempotency_key       varchar(80),
    -- Who is asking, independent of any client key: "u:<seeker id>" or
    -- "p:<phone digits>". See LeadDedupe.
    dedupe_key            varchar(64)  NOT NULL,
    first_responded_at    timestamptz,
    follow_up_at          timestamptz,
    follow_up_notified_at timestamptz,
    created_at            timestamptz  NOT NULL DEFAULT now(),
    updated_at            timestamptz  NOT NULL DEFAULT now(),
    version               bigint       NOT NULL DEFAULT 0,

    CONSTRAINT ck_leads_status CHECK (status IN ('NEW', 'CONTACTED', 'QUALIFIED', 'CLOSED', 'SPAM'))
);

CREATE INDEX ix_leads_listing ON leads (listing_id, created_at DESC);
CREATE INDEX ix_leads_seeker ON leads (seeker_id, created_at DESC);
-- Partial unique index: dedupes retries without forcing every lead to carry a key.
CREATE UNIQUE INDEX uq_leads_idempotency ON leads (idempotency_key)
    WHERE idempotency_key IS NOT NULL;
-- The natural-key lookup ("same person, same listing, last 24h").
CREATE INDEX ix_leads_dedupe ON leads (listing_id, dedupe_key, created_at DESC);
-- The reminder job's hot query only ever looks at pending reminders.
CREATE INDEX ix_leads_follow_up_pending ON leads (follow_up_at)
    WHERE follow_up_at IS NOT NULL AND follow_up_notified_at IS NULL;

-- ---------------------------------------------------------------------------
-- lead_notes -- the owner's private notes on an enquiry
-- ---------------------------------------------------------------------------
CREATE TABLE lead_notes (
    id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    lead_id    uuid          NOT NULL REFERENCES leads (id) ON DELETE CASCADE,
    author_id  uuid          NOT NULL,
    body       varchar(2000) NOT NULL,
    created_at timestamptz   NOT NULL DEFAULT now()
);

CREATE INDEX ix_lead_notes_lead ON lead_notes (lead_id, created_at DESC);
