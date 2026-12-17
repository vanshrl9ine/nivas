-- ---------------------------------------------------------------------------
-- Weekly seller digest (BE2-28, F-47).
--
-- lead_facts.source says how a lead was made, so the digest can count
-- enquiries and contact reveals apart. Rows from before this migration are
-- left NULL and counted as enquiries (the only kind there was before reveals).
--
-- weekly_digests records each digest requested, keyed by seller and week, in
-- the same transaction as its outbox command: a second run of the job (a
-- second replica, a manual trigger) for that week sends nothing more.
-- ---------------------------------------------------------------------------

ALTER TABLE lead_facts ADD COLUMN source varchar(16);

-- The digest reads one week across all sellers.
CREATE INDEX ix_lead_facts_created ON lead_facts (created_at);
CREATE INDEX ix_listing_view_daily_day ON listing_view_daily (day);

CREATE TABLE weekly_digests (
    owner_id     uuid        NOT NULL,
    week_start   date        NOT NULL,
    views        integer     NOT NULL,
    leads        integer     NOT NULL,
    listings     integer     NOT NULL,
    requested_at timestamptz NOT NULL DEFAULT now(),

    PRIMARY KEY (owner_id, week_start),
    CONSTRAINT ck_weekly_digests_monday CHECK (extract(isodow FROM week_start) = 1)
);
