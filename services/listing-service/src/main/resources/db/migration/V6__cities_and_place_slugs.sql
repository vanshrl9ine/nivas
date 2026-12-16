-- Places: a city registry, URL slugs for localities, and slug history.
--
-- Until now a city was whatever text a seller typed, so the index held
-- "Bengaluru" and "bengaluru" side by side and test cities like "qatown18588".
-- `cities` is the registry listings are validated against (BE1-02); every
-- public URL uses its lowercase slug.
--
-- Localities keep their global `slug` (bengaluru-koramangala), which is the
-- API and search key, and gain `url_slug` (koramangala), unique within the
-- city, for URLs such as /rent/flats-in-koramangala-bengaluru.
--
-- `place_slug_redirects` keeps old and alternative names working: aliases
-- (bangalore -> bengaluru) and, later, renames. The resolver answers MOVED for
-- them so the web can 308 to the canonical URL.
--
-- `place_reference.version` changes whenever any of the three tables does. It
-- is the ETag of every places response and the `version` of /internal/places,
-- so caches (the CDN, search-service) can tell a stale copy cheaply.

CREATE TABLE cities (
    id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    slug       varchar(80)  NOT NULL,
    name       varchar(80)  NOT NULL,
    state      varchar(80)  NOT NULL,
    latitude   double precision,
    longitude  double precision,
    active     boolean      NOT NULL DEFAULT true,
    created_at timestamptz  NOT NULL DEFAULT now(),
    updated_at timestamptz  NOT NULL DEFAULT now(),

    CONSTRAINT uq_cities_slug UNIQUE (slug),
    CONSTRAINT ck_cities_slug CHECK (slug ~ '^[a-z0-9]+(-[a-z0-9]+)*$'),
    CONSTRAINT ck_cities_lat CHECK (latitude IS NULL OR latitude BETWEEN -90 AND 90),
    CONSTRAINT ck_cities_lon CHECK (longitude IS NULL OR longitude BETWEEN -180 AND 180)
);

-- One registry entry per spelling, whatever the case.
CREATE UNIQUE INDEX uq_cities_name_lower ON cities (lower(name));

-- Same rule as Slugs.slugify in nivas-commons for the ASCII names in use.
CREATE FUNCTION place_slug(input text) RETURNS text
    LANGUAGE sql IMMUTABLE STRICT AS $$
    SELECT trim(BOTH '-' FROM regexp_replace(
        regexp_replace(replace(lower(input), '&', ' and '), '[''’]', '', 'g'),
        '[^a-z0-9]+', '-', 'g'))
$$;

-- Seed from the cities localities already name. Centres for the launch cities
-- are the commonly used city coordinates; anything else gets the average of
-- its localities.
WITH centres (slug, latitude, longitude) AS (
    VALUES ('bengaluru', 12.97, 77.59),
           ('chennai',   13.08, 80.27),
           ('delhi',     28.61, 77.21),
           ('gurugram',  28.46, 77.03),
           ('hyderabad', 17.39, 78.49),
           ('mumbai',    19.08, 72.88),
           ('noida',     28.54, 77.39),
           ('pune',      18.52, 73.86)
), named AS (
    SELECT place_slug(city)                     AS slug,
           (array_agg(city ORDER BY city))[1]   AS name,
           (array_agg(state ORDER BY state))[1] AS state,
           avg(latitude)                        AS latitude,
           avg(longitude)                       AS longitude
    FROM localities
    WHERE place_slug(city) <> ''
    GROUP BY place_slug(city)
)
INSERT INTO cities (slug, name, state, latitude, longitude)
SELECT n.slug, n.name, n.state,
       coalesce(c.latitude, round(n.latitude::numeric, 4)::double precision),
       coalesce(c.longitude, round(n.longitude::numeric, 4)::double precision)
FROM named n
LEFT JOIN centres c ON c.slug = n.slug;

ALTER TABLE localities
    ADD COLUMN city_id  uuid REFERENCES cities (id),
    ADD COLUMN url_slug varchar(120);

UPDATE localities l
SET city_id = c.id,
    city    = c.name
FROM cities c
WHERE c.slug = place_slug(l.city);

-- koramangala for bengaluru-koramangala. A slug without the city prefix, or one
-- whose short form would collide inside the city, keeps its full form.
WITH proposed AS (
    SELECT l.id,
           CASE WHEN l.slug LIKE c.slug || '-%' THEN substr(l.slug, length(c.slug) + 2) ELSE l.slug END AS short
    FROM localities l
    JOIN cities c ON c.id = l.city_id
), ranked AS (
    SELECT id, short, count(*) OVER (PARTITION BY l.city_id, short) AS uses
    FROM proposed p
    JOIN localities l USING (id)
)
UPDATE localities l
SET url_slug = CASE WHEN r.uses = 1 THEN r.short ELSE l.slug END
FROM ranked r
WHERE r.id = l.id;

ALTER TABLE localities
    ALTER COLUMN city_id SET NOT NULL,
    ALTER COLUMN url_slug SET NOT NULL,
    ADD CONSTRAINT uq_localities_city_url_slug UNIQUE (city_id, url_slug),
    ADD CONSTRAINT ck_localities_url_slug CHECK (url_slug ~ '^[a-z0-9]+(-[a-z0-9]+)*$');

-- A locality written without the new columns (an older admin script, a test
-- fixture) is attached to its city by name, the city being registered if it is
-- new, and given a URL slug the same way the backfill above did.
CREATE FUNCTION localities_fill_place() RETURNS trigger
    LANGUAGE plpgsql AS $$
DECLARE
    found_city cities%ROWTYPE;
BEGIN
    IF NEW.city_id IS NULL THEN
        SELECT * INTO found_city FROM cities WHERE slug = place_slug(NEW.city) OR lower(name) = lower(NEW.city)
            ORDER BY slug = place_slug(NEW.city) DESC LIMIT 1;
        IF NOT FOUND THEN
            INSERT INTO cities (slug, name, state, latitude, longitude)
            VALUES (place_slug(NEW.city), NEW.city, NEW.state, NEW.latitude, NEW.longitude)
            RETURNING * INTO found_city;
        END IF;
        NEW.city_id := found_city.id;
    ELSE
        SELECT * INTO found_city FROM cities WHERE id = NEW.city_id;
    END IF;
    NEW.city := found_city.name;
    IF NEW.url_slug IS NULL THEN
        NEW.url_slug := CASE WHEN NEW.slug LIKE found_city.slug || '-%'
                             THEN substr(NEW.slug, length(found_city.slug) + 2) ELSE NEW.slug END;
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER trg_localities_fill_place
    BEFORE INSERT OR UPDATE OF city, city_id ON localities
    FOR EACH ROW EXECUTE FUNCTION localities_fill_place();

CREATE INDEX ix_localities_city_id ON localities (city_id);

CREATE TABLE place_slug_redirects (
    id            bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    kind          varchar(16)  NOT NULL,
    -- CITY: the old or alternative city slug. LOCALITY: the city slug the old
    -- locality URL used.
    old_city_slug varchar(80)  NOT NULL,
    -- LOCALITY only: the old URL slug inside that city.
    old_slug      varchar(160),
    -- cities.id for CITY, localities.id for LOCALITY.
    target_id     uuid         NOT NULL,
    created_at    timestamptz  NOT NULL DEFAULT now(),

    CONSTRAINT ck_place_slug_redirects_kind CHECK (
        (kind = 'CITY' AND old_slug IS NULL) OR (kind = 'LOCALITY' AND old_slug IS NOT NULL)),
    CONSTRAINT ck_place_slug_redirects_old_city CHECK (old_city_slug ~ '^[a-z0-9]+(-[a-z0-9]+)*$')
);

CREATE UNIQUE INDEX uq_place_slug_redirects_old
    ON place_slug_redirects (kind, old_city_slug, coalesce(old_slug, ''));

INSERT INTO place_slug_redirects (kind, old_city_slug, target_id)
SELECT 'CITY', a.alias, c.id
FROM (VALUES ('bangalore', 'bengaluru'),
             ('gurgaon',   'gurugram'),
             ('bombay',    'mumbai'),
             ('madras',    'chennai'),
             ('new-delhi', 'delhi')) AS a (alias, target)
JOIN cities c ON c.slug = a.target;

CREATE TABLE place_reference (
    id      smallint PRIMARY KEY DEFAULT 1,
    version bigint   NOT NULL,

    CONSTRAINT ck_place_reference_single CHECK (id = 1)
);

INSERT INTO place_reference (id, version) VALUES (1, 1);

CREATE FUNCTION place_reference_bump() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    UPDATE place_reference SET version = version + 1 WHERE id = 1;
    RETURN NULL;
END
$$;

CREATE TRIGGER trg_cities_reference_version
    AFTER INSERT OR UPDATE OR DELETE ON cities
    FOR EACH STATEMENT EXECUTE FUNCTION place_reference_bump();

CREATE TRIGGER trg_localities_reference_version
    AFTER INSERT OR UPDATE OR DELETE ON localities
    FOR EACH STATEMENT EXECUTE FUNCTION place_reference_bump();

CREATE TRIGGER trg_place_slug_redirects_reference_version
    AFTER INSERT OR UPDATE OR DELETE ON place_slug_redirects
    FOR EACH STATEMENT EXECUTE FUNCTION place_reference_bump();
