-- ---------------------------------------------------------------------------
-- Scope keys become slugs (BE2-14, tech-design §A4.2, T-05).
--
-- Until now a CITY surface was partitioned by the lowercased display name of
-- the listing's city ("bengaluru", "new delhi") and a LOCALITY surface by the
-- listing's locality slug. Serving reads by slug: search asks for the city
-- slug of the page being rendered ("new-delhi") and the global locality slug
-- ("bengaluru-koramangala"). A key spelled any other way is a partition that
-- nobody reads, so every key is rewritten here, once, in the same way
-- com.nivas.common.Slugs.slugify spells it: lower case, apostrophes dropped,
-- "&" as "and", every other run of non-alphanumerics one hyphen, no hyphen at
-- either end. Already-slug keys (every locality key, every one-word city) are
-- unchanged by it.
--
-- The listing replica keeps the city slug too, so checkout can take the scope
-- from it. Until listing-service sends citySlug on every snapshot (BE1-02) the
-- service derives it from the city name with the same rule.
-- ---------------------------------------------------------------------------

-- Dropped at the end: only this migration needs it in SQL.
CREATE FUNCTION v6_slug(value text) RETURNS text
    LANGUAGE sql IMMUTABLE STRICT AS $$
    SELECT trim(BOTH '-' FROM left(trim(BOTH '-' FROM regexp_replace(
        lower(regexp_replace(replace(value, '&', ' and '), '[''‘’ʼ`´]', '', 'g')),
        '[^a-z0-9]+', '-', 'g')), 80))
$$;

-- -- the listing replica ----------------------------------------------------

ALTER TABLE listing_ref ADD COLUMN city_slug varchar(80);

UPDATE listing_ref SET city_slug = v6_slug(city) WHERE city IS NOT NULL;

COMMENT ON COLUMN listing_ref.city_slug IS
    'The listing''s city slug: the scope key of its CITY surfaces.';
COMMENT ON COLUMN listing_ref.locality_slug IS
    'The listing''s global locality slug (bengaluru-koramangala): the scope key of its LOCALITY surfaces.';

-- -- placements ---------------------------------------------------------------

-- Every scoped key, city and locality alike, in slug form. National keys are
-- the empty string and stay so.
UPDATE placements
SET scope_key = v6_slug(scope_key), updated_at = now()
WHERE scope_key <> '' AND scope_key <> v6_slug(scope_key);

-- A locality key written without its city ("koramangala") names no locality
-- in particular: the same name exists in more than one city. Where the
-- placement's listing is in that locality, use its global slug.
UPDATE placements p
SET scope_key = r.locality_slug, updated_at = now()
FROM listing_ref r, placement_surfaces s
WHERE p.property_id = r.id
  AND s.code = p.surface
  AND s.scope_type = 'LOCALITY'
  AND r.city_slug IS NOT NULL
  AND r.locality_slug = r.city_slug || '-' || p.scope_key;

COMMENT ON COLUMN placements.scope_key IS
    'What the surface is partitioned by: the city slug for CITY surfaces, the global locality slug for LOCALITY '
    'surfaces, the empty string for national ones.';

-- -- orders ---------------------------------------------------------------------

-- An unpaid order books its placements from this column when it is paid, so
-- it must be in the same form as the keys it will book.
UPDATE orders
SET city = v6_slug(city)
WHERE city IS NOT NULL AND city <> v6_slug(city);

DROP FUNCTION v6_slug(text);
