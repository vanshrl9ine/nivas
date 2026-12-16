-- What a public listing page shows about its seller (BE1-05, F-30), replicated
-- from UserChanged for every user, not only sellers: report handling (BE1-11)
-- reads phone_verified for reporters too.
ALTER TABLE seller_profiles
    ADD COLUMN phone_verified    boolean      NOT NULL DEFAULT false,
    ADD COLUMN agency_name       varchar(160),
    ADD COLUMN agent_rera_number varchar(64),
    ADD COLUMN agent_rera_state  varchar(80);
