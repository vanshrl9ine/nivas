-- An Idempotency-Key identifies a retry of one person's enquiry about one
-- listing. Unique on the key alone, another caller reusing the same key (on
-- any listing) had their enquiry silently dropped and was handed the first
-- caller's lead (API-6).
DROP INDEX uq_leads_idempotency;
CREATE UNIQUE INDEX uq_leads_idempotency ON leads (listing_id, dedupe_key, idempotency_key)
    WHERE idempotency_key IS NOT NULL;
