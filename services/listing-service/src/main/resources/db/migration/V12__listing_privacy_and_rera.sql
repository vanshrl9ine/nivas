-- Listing privacy and seller fields (BE1-16; F-27, F-30, F-46, F-14).
--
-- address_visibility: whether the street address may be shown publicly. PRIVATE
-- keeps the address line out of every public payload and coarsens the map
-- position to 2 decimal places (about 1 km); the address is given only through
-- a contact reveal. Existing listings take the default their seller would get
-- today: PRIVATE for owners, PUBLIC for agents.
--
-- contact_preference and conquest_opt_out (F-46) default to today's behaviour;
-- the API for them is BE1-22.
--
-- cities.pincode_prefixes: the first three digits of the PIN codes a city's
-- listings may use (F-14, checked from BE1-17). A city with none is not checked.

ALTER TABLE properties
    ADD COLUMN address_visibility varchar(8)  NOT NULL DEFAULT 'PRIVATE',
    ADD COLUMN contact_preference varchar(20) NOT NULL DEFAULT 'PHONE_AND_ENQUIRY',
    ADD COLUMN conquest_opt_out   boolean     NOT NULL DEFAULT false,
    ADD CONSTRAINT ck_properties_address_visibility CHECK (address_visibility IN ('PUBLIC', 'PRIVATE')),
    ADD CONSTRAINT ck_properties_contact_preference
        CHECK (contact_preference IN ('PHONE_AND_ENQUIRY', 'ENQUIRY_ONLY'));

UPDATE properties p
SET address_visibility = 'PUBLIC'
FROM seller_profiles s
WHERE s.user_id = p.owner_id
  AND s.seller_type = 'AGENT';

ALTER TABLE cities
    ADD COLUMN pincode_prefixes varchar(3)[] NOT NULL DEFAULT '{}',
    ADD CONSTRAINT ck_cities_pincode_prefixes
        CHECK (array_position(pincode_prefixes, NULL) IS NULL
               AND array_to_string(pincode_prefixes, '') ~ '^([1-9][0-9]{2})*$');

UPDATE cities c
SET pincode_prefixes = v.prefixes
FROM (VALUES ('bengaluru', ARRAY['560', '561', '562']),
             ('chennai',   ARRAY['600', '601', '602', '603']),
             ('delhi',     ARRAY['110']),
             ('gurugram',  ARRAY['122']),
             ('hyderabad', ARRAY['500', '501', '502']),
             ('mumbai',    ARRAY['400', '401']),
             ('noida',     ARRAY['201']),
             ('pune',      ARRAY['411', '412'])) AS v (slug, prefixes)
WHERE c.slug = v.slug;
