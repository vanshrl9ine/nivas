-- Versions EntitlementChanged events per seller, so consumers can apply the
-- newest one by number rather than by timestamp (see EntitlementVersions).
CREATE TABLE entitlement_versions (
    user_id uuid   PRIMARY KEY,
    version bigint NOT NULL
);
