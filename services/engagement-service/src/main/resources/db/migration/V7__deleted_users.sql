-- Accounts their owners have deleted. engagement-service deletes what it held
-- for them (shortlist, saved searches, alerts, recently viewed); the id stays
-- here because an access token outlives the account by up to 15 minutes and
-- events of other topics can arrive later, and neither may bring data back.
CREATE TABLE deleted_users (
    user_id    uuid PRIMARY KEY,
    deleted_at timestamptz NOT NULL DEFAULT now()
);
