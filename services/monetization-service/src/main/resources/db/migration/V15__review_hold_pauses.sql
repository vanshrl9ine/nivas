-- ---------------------------------------------------------------------------
-- Report holds pause placements instead of releasing them (DEC-96, amends
-- DEC-55; review B2-W2-7).
--
-- placements.paused_from is the first day not delivered while the listing is
-- held for review; the placement stays ACTIVE and keeps its slot. Held days
-- are credited when the hold ends: a REVIEW_HOLD credit note per hold on
-- restore, or the release note counted from paused_from on a close.
--
-- credit_notes.held_from names the hold a REVIEW_HOLD note is for. A
-- placement keeps at most one release note, and one REVIEW_HOLD note per hold.
-- No backfill: placements released by a hold before this stay released.
-- ---------------------------------------------------------------------------

ALTER TABLE placements ADD COLUMN paused_from date;

CREATE INDEX ix_placements_paused ON placements (property_id) WHERE paused_from IS NOT NULL;

ALTER TABLE credit_notes ADD COLUMN held_from date;

ALTER TABLE credit_notes DROP CONSTRAINT uq_credit_notes_placement;
CREATE UNIQUE INDEX uq_credit_notes_placement_release ON credit_notes (placement_id)
    WHERE reason <> 'REVIEW_HOLD';
CREATE UNIQUE INDEX uq_credit_notes_placement_hold ON credit_notes (placement_id, held_from)
    WHERE reason = 'REVIEW_HOLD';

ALTER TABLE credit_notes ADD CONSTRAINT ck_credit_notes_held
    CHECK ((reason = 'REVIEW_HOLD') = (held_from IS NOT NULL));
