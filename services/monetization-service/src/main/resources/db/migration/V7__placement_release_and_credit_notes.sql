-- ---------------------------------------------------------------------------
-- Placements released early, and credit notes for the unused days (BE2-04).
--
-- A placement whose listing stops being ACTIVE (sold, rented, archived,
-- expired, paused, taken down) is RELEASED on the day it happens: the slot
-- goes back on sale from that day, and the buyer gets a credit note for the
-- days not delivered. An admin cancel (support, test teardown UAT-238) does the
-- same. CANCELLED keeps its round-1 meaning: a hold of an order never paid.
--
-- RELEASED rows keep their booked dates; released_on is the first day not
-- delivered. They are outside the exclusion constraint (ACTIVE only), so the
-- slot is free again at once.
-- ---------------------------------------------------------------------------

ALTER TABLE placements DROP CONSTRAINT ck_placements_status;
ALTER TABLE placements ADD CONSTRAINT ck_placements_status
    CHECK (status IN ('ACTIVE', 'CANCELLED', 'EXPIRED', 'RELEASED'));

ALTER TABLE placements ADD COLUMN released_on    date;
ALTER TABLE placements ADD COLUMN release_reason varchar(24);

ALTER TABLE placements ADD CONSTRAINT ck_placements_release CHECK (
    (status = 'RELEASED') = (released_on IS NOT NULL AND release_reason IS NOT NULL));
ALTER TABLE placements ADD CONSTRAINT ck_placements_release_reason CHECK (
    release_reason IS NULL OR release_reason IN ('LISTING_CLOSED', 'ADMIN_CANCELLED'));

-- The locality's display name, for "Koramangala, Bengaluru" on the order page.
ALTER TABLE listing_ref ADD COLUMN locality_name varchar(120);

-- ---------------------------------------------------------------------------
-- credit_note_counters / credit_notes -- gapless per financial year, like
-- invoices (see V1 for why a counter row and not a sequence). A credit note
-- reverses part of an invoice, so it carries the invoice's number, rate and
-- supply type, and its GST is carved out of its total the same way.
-- ---------------------------------------------------------------------------

CREATE TABLE credit_note_counters (
    financial_year varchar(7) PRIMARY KEY,
    last_number    bigint     NOT NULL DEFAULT 0,

    CONSTRAINT ck_credit_note_counters_number CHECK (last_number >= 0)
);

CREATE TABLE credit_notes (
    id                 uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    order_id           uuid         NOT NULL REFERENCES orders (id),
    placement_id       uuid         NOT NULL REFERENCES placements (id),
    user_id            uuid         NOT NULL,
    credit_note_number varchar(32)  NOT NULL,
    financial_year     varchar(7)   NOT NULL,
    sequence_number    bigint       NOT NULL,
    issued_at          timestamptz  NOT NULL,
    invoice_number     varchar(32)  NOT NULL,
    reason             varchar(24)  NOT NULL,
    days_unused        integer      NOT NULL,
    days_booked        integer      NOT NULL,

    currency           varchar(3)   NOT NULL,
    total_paise        bigint       NOT NULL,
    taxable_paise      bigint       NOT NULL,
    cgst_paise         bigint       NOT NULL DEFAULT 0,
    sgst_paise         bigint       NOT NULL DEFAULT 0,
    igst_paise         bigint       NOT NULL DEFAULT 0,
    gst_rate_percent   smallint     NOT NULL,
    supply_type        varchar(8)   NOT NULL,

    created_at         timestamptz  NOT NULL DEFAULT now(),

    -- A placement is released once, so it is credited once.
    CONSTRAINT uq_credit_notes_placement UNIQUE (placement_id),
    CONSTRAINT uq_credit_notes_number UNIQUE (credit_note_number),
    CONSTRAINT uq_credit_notes_sequence UNIQUE (financial_year, sequence_number),
    CONSTRAINT ck_credit_notes_days CHECK (days_unused > 0 AND days_unused <= days_booked),
    CONSTRAINT ck_credit_notes_positive CHECK (total_paise > 0),
    CONSTRAINT ck_credit_notes_sum CHECK (
        total_paise = taxable_paise + cgst_paise + sgst_paise + igst_paise),
    CONSTRAINT ck_credit_notes_supply CHECK (
        (supply_type = 'INTRA' AND igst_paise = 0)
        OR (supply_type = 'INTER' AND cgst_paise = 0 AND sgst_paise = 0))
);

CREATE INDEX ix_credit_notes_order ON credit_notes (order_id, issued_at);
