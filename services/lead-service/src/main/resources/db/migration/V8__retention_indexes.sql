-- LeadRetentionJob deletes leads and contact_reveals older than 24 months, a
-- batch at a time: each batch finds its oldest rows by these.
CREATE INDEX ix_leads_created ON leads (created_at);
CREATE INDEX ix_contact_reveals_revealed ON contact_reveals (revealed_at);

-- Deleting a lead looks up the reveals that point at it (ON DELETE SET NULL);
-- without this, every deleted lead would scan the whole table.
CREATE INDEX ix_contact_reveals_lead ON contact_reveals (lead_id) WHERE lead_id IS NOT NULL;
