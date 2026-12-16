-- BE3-05: a repeat enquiry inside the dedupe window is no longer dropped: its
-- message is kept on the existing lead as a note from the enquirer. An
-- anonymous enquirer has no account id, so the author may be absent; the flag
-- tells the seller's own notes apart from the enquirer's messages.

ALTER TABLE lead_notes ALTER COLUMN author_id DROP NOT NULL;
ALTER TABLE lead_notes ADD COLUMN from_enquirer boolean NOT NULL DEFAULT false;
ALTER TABLE lead_notes ADD CONSTRAINT ck_lead_notes_author
    CHECK (from_enquirer OR author_id IS NOT NULL);
