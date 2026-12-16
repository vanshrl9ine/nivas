-- Review B3-W2-4: with two engagement instances, both ran the digest for the
-- same saved search at once; the one that lost the listing claims moved the
-- watermark past listings that were never sent. An instance now takes a short
-- lease on the row (an atomic UPDATE, no transaction held across the search
-- call) before it works on a search, and the other instance skips it.
ALTER TABLE saved_searches ADD COLUMN alert_lease_until timestamptz;
