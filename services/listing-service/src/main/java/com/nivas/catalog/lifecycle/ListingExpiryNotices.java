package com.nivas.catalog.lifecycle;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.nivas.catalog.domain.Property;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.NotificationRequested;
import com.nivas.contracts.events.Topics;
import com.nivas.messaging.OutboxRecorder;

/**
 * Tells sellers their listing is about to drop out of search, and when it has
 * (PM-11). Before this a listing expired silently, and the first a seller knew
 * of it was the enquiries stopping.
 *
 * <p>Both go through the outbox as {@code NotificationRequested}, like every
 * other producer: notification-service owns the wording and the channel. Each
 * carries a dedupe key built from the listing and the expiry it is about, so a
 * refresh (which moves the expiry) re-arms the reminder and a re-run does not
 * repeat it.
 */
@Component
public class ListingExpiryNotices {

    static final String TEMPLATE_LIVE = "listing.live";
    static final String TEMPLATE_EXPIRING = "listing.expiring";
    static final String TEMPLATE_EXPIRED = "listing.expired";
    /** How long before expiry the seller is reminded. */
    static final Duration REMIND_BEFORE = Duration.ofDays(3);

    private static final Logger log = LoggerFactory.getLogger(ListingExpiryNotices.class);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)
            .withZone(ZoneId.of("Asia/Kolkata"));
    private static final int BATCH = 200;

    private final JdbcTemplate jdbc;
    private final OutboxRecorder outbox;
    private final TransactionTemplate transactions;
    private final Clock clock;

    public ListingExpiryNotices(JdbcTemplate jdbc, OutboxRecorder outbox, TransactionTemplate transactions,
            Clock clock) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.transactions = transactions;
        this.clock = clock;
    }

    /**
     * Reminds the owner of every live listing that expires within
     * {@link #REMIND_BEFORE} and has not been reminded about that expiry.
     *
     * @return how many reminders were recorded
     */
    public int remindExpiring() {
        Instant now = clock.instant();
        List<UUID> due = jdbc.queryForList("""
                SELECT p.id FROM properties p
                WHERE p.status = 'ACTIVE' AND p.expires_at > ? AND p.expires_at <= ?
                  AND NOT EXISTS (SELECT 1 FROM listing_expiry_reminders r
                                  WHERE r.property_id = p.id AND r.expires_at = p.expires_at)
                ORDER BY p.expires_at
                LIMIT ?
                """, UUID.class, Timestamp.from(now), Timestamp.from(now.plus(REMIND_BEFORE)), BATCH);
        int sent = 0;
        for (UUID id : due) {
            try {
                if (Boolean.TRUE.equals(transactions.execute(status -> remindOne(id, now)))) {
                    sent++;
                }
            } catch (RuntimeException e) {
                log.warn("Could not remind the owner of listing {}: {}", id, e.toString());
            }
        }
        if (sent > 0) {
            log.info("Reminded {} seller(s) of an expiring listing", sent);
        }
        return sent;
    }

    /**
     * Claims the reminder and records it in one transaction. The claim is an
     * insert that does nothing on conflict, so two replicas running the job at
     * once send it once.
     */
    private boolean remindOne(UUID id, Instant now) {
        List<Map<String, Object>> claimed = jdbc.queryForList("""
                INSERT INTO listing_expiry_reminders (property_id, expires_at)
                SELECT id, expires_at FROM properties
                WHERE id = ? AND status = 'ACTIVE' AND expires_at > ? AND expires_at <= ?
                ON CONFLICT DO NOTHING
                RETURNING expires_at
                """, id, Timestamp.from(now), Timestamp.from(now.plus(REMIND_BEFORE)));
        if (claimed.isEmpty()) {
            return false; // refreshed, closed or already reminded since the scan
        }
        Map<String, Object> listing = jdbc.queryForMap(
                "SELECT owner_id, title, city, public_ref FROM properties WHERE id = ?", id);
        Instant expiresAt = ((Timestamp) claimed.getFirst().get("expires_at")).toInstant();
        Map<String, String> params = params(id, (String) listing.get("title"), (String) listing.get("city"),
                (String) listing.get("public_ref"));
        dated(params, expiresAt);
        // The email's "Keep it live" opens the listing with Refresh ready (BE1-19).
        params.put("url", "/dashboard/listings/" + id + "?action=refresh");
        record(TEMPLATE_EXPIRING, id, (UUID) listing.get("owner_id"), "expiring:" + expiresAt.toEpochMilli(),
                params);
        return true;
    }

    /** Called by the expiry itself, inside its transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void expired(Property property, Instant expiresAt) {
        Map<String, String> params = params(property.getId(), property.getTitle(), property.getCity(),
                property.getPublicRef());
        dated(params, expiresAt);
        record(TEMPLATE_EXPIRED, property.getId(), property.getOwnerId(), "expired:" + expiresAt.toEpochMilli(),
                params);
    }

    /**
     * A listing went live for the first time (BE1-19), inside the publish
     * transaction. Once per listing: a repost or a moderator's restore is not news.
     *
     * @param listingPath the public page, {@code /properties/{slug}-{ref}}
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void live(Property property, String listingPath) {
        Map<String, String> params = params(property.getId(), property.getTitle(), property.getCity(),
                property.getPublicRef());
        if (listingPath != null) {
            params.put("listingUrl", listingPath);
        }
        record(TEMPLATE_LIVE, property.getId(), property.getOwnerId(), "live", params);
    }

    private static Map<String, String> params(UUID listingId, String title, String city, String ref) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("listingId", listingId.toString());
        params.put("listingTitle", title);
        if (city != null) {
            params.put("city", city);
        }
        if (ref != null) {
            params.put("ref", ref);
        }
        // A site path, never an absolute URL: a notification can only send the
        // seller somewhere on Nivas.
        params.put("url", "/dashboard/listings/" + listingId);
        return params;
    }

    private static void dated(Map<String, String> params, Instant expiresAt) {
        params.put("expiresAt", expiresAt.toString());
        params.put("expiresOn", DAY.format(expiresAt));
    }

    /**
     * In the app and by email (§3.17.4: LISTING_UPDATES, which the seller can
     * turn off for email). Each channel has its own dedupe key, built from the
     * listing and what the notice is about, so a re-run repeats neither.
     */
    private void record(String template, UUID listingId, UUID ownerId, String about, Map<String, String> params) {
        String dedupeKey = "listing:" + listingId + ":" + about;
        for (String channel : CHANNELS) {
            String key = "IN_APP".equals(channel) ? dedupeKey : dedupeKey + ":" + channel.toLowerCase(Locale.ROOT);
            outbox.record(Topics.NOTIFICATION, EventTypes.NOTIFICATION_REQUESTED, listingId.toString(), 0,
                    new NotificationRequested(key, template, ownerId, null, channel, Map.copyOf(params)));
        }
    }

    private static final List<String> CHANNELS = List.of("IN_APP", "EMAIL");
}
