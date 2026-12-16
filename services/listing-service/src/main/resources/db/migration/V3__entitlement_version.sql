-- Entitlement events are now versioned per seller; keep the newest one seen.
ALTER TABLE seller_entitlements ADD COLUMN source_version bigint NOT NULL DEFAULT 0;
