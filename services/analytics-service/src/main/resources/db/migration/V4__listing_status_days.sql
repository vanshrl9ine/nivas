-- ---------------------------------------------------------------------------
-- Listing status by day (BE2-16, F-08): whether a promoted listing could be
-- served on a day, for the delivery report's "why so few?" note. Written from
-- listing snapshots; a day without a row inherits the last day before it.
--
-- listing_facts also keeps the public identity of a listing (ref, slug, city
-- slug), so an email click can be sent to the listing page, or to its city when
-- the listing has gone (§3.11).
-- ---------------------------------------------------------------------------

CREATE TABLE listing_status_days (
    listing_id uuid    NOT NULL,
    day        date    NOT NULL,
    eligible   boolean NOT NULL,
    version    bigint  NOT NULL,

    PRIMARY KEY (listing_id, day)
);

ALTER TABLE listing_facts
    ADD COLUMN ref       varchar(16),
    ADD COLUMN slug      varchar(160),
    ADD COLUMN city_slug varchar(80);
