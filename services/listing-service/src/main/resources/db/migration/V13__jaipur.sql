-- Jaipur joins the registry as an active city (DEC-39, BE1-17): fixtures and
-- UAT-209 need a real "active city, no listings yet" case, and that is a real
-- launch state. No localities yet: a listing there names the city only.
INSERT INTO cities (slug, name, state, latitude, longitude, active, pincode_prefixes)
VALUES ('jaipur', 'Jaipur', 'Rajasthan', 26.91, 75.79, true, ARRAY['302', '303'])
ON CONFLICT (slug) DO UPDATE
    SET active = true,
        pincode_prefixes = EXCLUDED.pincode_prefixes,
        updated_at = now();
