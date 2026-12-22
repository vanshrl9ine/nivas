package com.nivas.shortlist.pricewatch;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.NotificationRequested;
import com.nivas.contracts.events.Topics;
import com.nivas.listingref.ListingRef;
import com.nivas.messaging.OutboxRecorder;
import com.nivas.savedsearch.AlertComposer;
import com.nivas.savedsearch.ContactRedaction;
import com.nivas.savedsearch.ListingHeadline;

/**
 * Price-drop alerts on shortlisted homes (BE3-19, F-39): when a live listing's
 * price falls by at least 1 %, everyone who shortlisted it gets
 * {@code shortlist.price_drop} (ALERTS, in the app and by email; their
 * preferences decide what goes out), at most three a day per person.
 *
 * <p>The last price is the listing replica's, so this runs in the snapshot's
 * transaction, before nothing else has changed: a redelivered or stale
 * snapshot changes nothing and alerts nobody. Each alert is recorded with the
 * listing version, so one price change alerts a person once.
 */
@Component
public class PriceDropAlerts {

    public static final String TEMPLATE = "shortlist.price_drop";
    /** The smallest drop worth telling anyone about. */
    static final BigDecimal MIN_DROP = new BigDecimal("0.01");
    static final int DAILY_CAP = 3;

    private final JdbcClient jdbc;
    private final OutboxRecorder outbox;

    public PriceDropAlerts(JdbcClient jdbc, OutboxRecorder outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    /**
     * @param before the replica's price before this snapshot was applied
     * @return how many people were alerted
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public int onPriceChange(ListingRef listing, BigDecimal before) {
        BigDecimal after = listing.getPrice();
        if (!listing.isActive() || !isDrop(before, after)) {
            return 0;
        }
        List<UUID> watchers = jdbc.sql("SELECT user_id FROM shortlists WHERE property_id = :id ORDER BY created_at")
                .param("id", listing.getId()).query(UUID.class).list();
        int alerted = 0;
        for (UUID user : watchers) {
            if (alert(user, listing, before, after)) {
                alerted++;
            }
        }
        return alerted;
    }

    /** For a deleted account, once it is in {@code deleted_users}: an alert under way finishes first, a later one stops. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void forget(UUID user) {
        lock(user);
        jdbc.sql("DELETE FROM shortlist_price_alerts WHERE user_id = :u").param("u", user).update();
    }

    /** One person's count at a time, across listings arriving on other partitions. */
    private void lock(UUID user) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtext(:key))").param("key", "price-drop:" + user)
                .query(Object.class).single();
    }

    static boolean isDrop(BigDecimal before, BigDecimal after) {
        if (before == null || after == null || before.signum() <= 0 || after.signum() <= 0
                || after.compareTo(before) >= 0) {
            return false;
        }
        return before.subtract(after).divide(before, 6, RoundingMode.HALF_UP).compareTo(MIN_DROP) >= 0;
    }

    private boolean alert(UUID user, ListingRef listing, BigDecimal before, BigDecimal after) {
        lock(user);
        long today = jdbc.sql("""
                SELECT count(*) FROM shortlist_price_alerts
                WHERE user_id = :u AND sent_at > now() - interval '24 hours'""")
                .param("u", user).query(Long.class).single();
        if (today >= DAILY_CAP) {
            return false;
        }
        int recorded = jdbc.sql("""
                INSERT INTO shortlist_price_alerts (user_id, listing_id, listing_version, old_price, new_price)
                SELECT :u, :l, :v, :old, :new
                WHERE NOT EXISTS (SELECT 1 FROM deleted_users WHERE user_id = :u)
                ON CONFLICT DO NOTHING""")
                .param("u", user).param("l", listing.getId()).param("v", listing.getVersion())
                .param("old", before).param("new", after).update();
        if (recorded == 0) {
            return false;
        }
        Map<String, String> params = params(listing, before, after);
        String key = "shortlist:" + listing.getId() + ":price:" + listing.getVersion() + ":" + user;
        outbox.record(Topics.NOTIFICATION, EventTypes.NOTIFICATION_REQUESTED, user.toString(), 0,
                new NotificationRequested(key, TEMPLATE, user, null, "IN_APP", params));
        outbox.record(Topics.NOTIFICATION, EventTypes.NOTIFICATION_REQUESTED, user.toString(), 0,
                new NotificationRequested(key + ":email", TEMPLATE, user, null, "EMAIL", params));
        return true;
    }

    /** Generated names only, never the seller's title (review B3-W2-2); nothing about the seller. */
    static Map<String, String> params(ListingRef listing, BigDecimal before, BigDecimal after) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("listingId", listing.getId().toString());
        params.put("listingTitle", ListingHeadline.of(listing.getPropertyType(), listing.getBedrooms(),
                listing.getListingType(), null, null));
        String locality = ContactRedaction.redact(listing.getLocalityName());
        String city = ContactRedaction.redact(listing.getCity());
        String place = locality != null && city != null ? locality + ", " + city : locality != null ? locality : city;
        if (place != null) {
            params.put("city", place);
        }
        put(params, "price", AlertComposer.price(after, listing.getListingType()));
        put(params, "oldPrice", AlertComposer.price(before, listing.getListingType()));
        params.put("dropPercent", before.subtract(after).multiply(BigDecimal.valueOf(100))
                .divide(before, 0, RoundingMode.HALF_UP).toPlainString());
        if (listing.getRef() != null) {
            params.put("ref", listing.getRef());
            params.put("url", "/properties/" + listing.getRef());
        } else {
            params.put("url", "/shortlist");
        }
        return params;
    }

    private static void put(Map<String, String> params, String key, String value) {
        if (value != null) {
            params.put(key, value);
        }
    }
}
