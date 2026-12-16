-- BE3-19 (F-39): price-drop alerts on shortlisted homes. The last price of a
-- listing is the replica's (listing_ref.price, from snapshots); this table
-- records each alert sent, so one price change alerts a user once and a user
-- gets at most three a day.
CREATE TABLE shortlist_price_alerts (
    user_id         uuid          NOT NULL,
    listing_id      uuid          NOT NULL,
    listing_version bigint        NOT NULL,
    old_price       numeric(14,2) NOT NULL,
    new_price       numeric(14,2) NOT NULL,
    sent_at         timestamptz   NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, listing_id, listing_version)
);

CREATE INDEX ix_shortlist_price_alerts_user_sent ON shortlist_price_alerts (user_id, sent_at);
