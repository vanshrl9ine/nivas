-- Lead events now carry the lead's row version; keep the newest one applied so
-- a late, older event cannot move a lead's status backwards.
ALTER TABLE lead_facts ADD COLUMN last_version bigint NOT NULL DEFAULT 0;
