-- ---------------------------------------------------------------------------
-- V5 — inventory that is not always a city, and four new things to sell.
--
-- V3 assumed every scoped surface was scoped by city, so the column was called
-- `city`. Selling a slot at the top of one *locality* breaks that assumption:
-- the column has always really been "the key this surface is partitioned by",
-- and locality inventory is the point at which pretending otherwise starts
-- producing wrong names in every query that touches it.
-- ---------------------------------------------------------------------------

-- Postgres carries dependent objects — including the exclusion constraint and
-- its GiST index — through a rename, so this needs no constraint surgery.
ALTER TABLE placements RENAME COLUMN city TO scope_key;

COMMENT ON COLUMN placements.scope_key IS
    'What this surface is partitioned by: a lowercased city, a locality slug, '
    'or the empty string for national surfaces. Never null.';

-- The surface catalogue gains a scope type, so the application no longer has to
-- infer from a boolean whether "" means national or "unknown city".
ALTER TABLE placement_surfaces
    ADD COLUMN IF NOT EXISTS scope_type varchar(16) NOT NULL DEFAULT 'CITY';

UPDATE placement_surfaces SET scope_type = 'NONE'  WHERE city_scoped = false;
UPDATE placement_surfaces SET scope_type = 'CITY'  WHERE city_scoped = true;

-- city_scoped is now derivable from scope_type and would be a second source of
-- truth for the same fact.
ALTER TABLE placement_surfaces DROP COLUMN IF EXISTS city_scoped;

-- ---------------------------------------------------------------------------
-- new surfaces
-- ---------------------------------------------------------------------------

INSERT INTO placement_surfaces (code, name, scope_type, capacity, description) VALUES
    ('LOCALITY_TOP', 'Top of a locality', 'LOCALITY', 2,
     'Above organic results for one locality. Far cheaper than a whole city and '
     'far better targeted — most buyers search two or three localities, not a city.'),

    ('SIMILAR_RAIL', 'Similar-homes rail', 'CITY', 2,
     'A slot in the "similar homes" rail on other listings in the same city. '
     'Reaches a buyer who is already looking at a comparable home.'),

    ('SEARCH_SIDEBAR', 'Search sidebar', 'CITY', 1,
     'A single panel beside search results for a city.'),

    ('ALERT_EMAIL', 'Saved-search alert', 'NONE', 1,
     'One featured listing inside saved-search alert emails. The highest-intent '
     'audience on the platform: people who asked to be told when something new appears.')
ON CONFLICT (code) DO NOTHING;

-- ---------------------------------------------------------------------------
-- new packages
-- ---------------------------------------------------------------------------

INSERT INTO packages (code, name, description, package_type, price_paise, duration_days,
                      listing_quota, auto_verify, sort_order, active) VALUES
    ('BOOST_LOCALITY', 'Locality spotlight',
     'Sit above organic results in one locality for 30 days.',
     'BOOST', 29900, 30, NULL, false, 25, true),

    ('CONQUEST', 'Similar-homes placement',
     'Appear in the similar-homes rail on comparable listings across the city.',
     'BOOST', 149900, 30, NULL, false, 35, true),

    ('SEARCH_SPOTLIGHT', 'Search sidebar',
     'The sidebar panel next to every search result page for a city.',
     'BOOST', 199900, 30, NULL, false, 45, true),

    ('ALERT_SPONSOR', 'Alert sponsorship',
     'Featured inside saved-search alert emails for 30 days, nationwide.',
     'BOOST', 399900, 30, NULL, false, 55, true)
ON CONFLICT (code) DO NOTHING;

INSERT INTO package_surfaces (package_id, surface, slot_count)
SELECT p.id, s.surface, s.slot_count
FROM packages p
JOIN (VALUES
    ('BOOST_LOCALITY',   'LOCALITY_TOP',   1::smallint),
    ('CONQUEST',         'SIMILAR_RAIL',   1::smallint),
    ('SEARCH_SPOTLIGHT', 'SEARCH_SIDEBAR', 1::smallint),
    ('ALERT_SPONSOR',    'ALERT_EMAIL',    1::smallint)
) AS s(package_code, surface, slot_count) ON s.package_code = p.code
ON CONFLICT (package_id, surface) DO NOTHING;
