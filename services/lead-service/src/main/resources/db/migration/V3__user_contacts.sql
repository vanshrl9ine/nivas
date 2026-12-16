-- ---------------------------------------------------------------------------
-- user_contacts -- replica of identity's users, from nivas.user.v1 (BE3-03)
-- ---------------------------------------------------------------------------
-- Contact reveal needs two answers locally, without calling identity on every
-- click: has the person asking verified their phone, and what is the seller's
-- number. Written only by UserContactsListener; "newest version wins".
--
-- Personal data: this table holds phone numbers and emails. They leave this
-- service only in a reveal answer to a signed-in, phone-verified user and in
-- the seller's own lead list; never in events, logs or analytics.
CREATE TABLE user_contacts (
    user_id          uuid PRIMARY KEY,
    full_name        varchar(120),
    email            varchar(254),
    phone            varchar(20),
    phone_verified   boolean     NOT NULL DEFAULT false,
    role             varchar(16),
    agency_name      varchar(120),
    enabled          boolean     NOT NULL DEFAULT true,
    version          bigint      NOT NULL DEFAULT 0,
    updated_at       timestamptz NOT NULL DEFAULT now()
);
