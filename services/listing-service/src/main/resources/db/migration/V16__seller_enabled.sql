-- Whether the seller's account may still be used, from UserChanged.enabled: a listing of a disabled seller is
-- never put live again.
ALTER TABLE seller_profiles ADD COLUMN enabled boolean NOT NULL DEFAULT true;

-- Sellers whose listings were archived because they were disabled. closed_reason alone is not proof (a seller may
-- type any reason), so the profile must also be scrubbed, as identity-service sends every disabled account. A
-- disabled seller who had no open listing is not found here: the user republish (launch-backfill.md) sets the rest.
UPDATE seller_profiles s SET enabled = false
WHERE s.phone IS NULL AND NOT s.phone_verified AND s.agency_name IS NULL AND s.agent_rera_number IS NULL
  AND EXISTS (SELECT 1 FROM properties p
              WHERE p.owner_id = s.user_id AND p.status = 'ARCHIVED' AND p.closed_reason = 'SELLER_DISABLED');
