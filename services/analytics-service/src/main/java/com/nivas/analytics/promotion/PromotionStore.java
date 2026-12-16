package com.nivas.analytics.promotion;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** SQL of promotion counting (V3, V4). Callers own the transaction. */
@Repository
public class PromotionStore {

    /** What counting needs to know about a listing. */
    public record ListingState(UUID ownerId, String status, String ref, String slug, String citySlug) {

        boolean active() {
            return "ACTIVE".equals(status);
        }
    }

    /** A click as it was taken in. */
    public record RecordedClick(UUID placementId, UUID listingId, String channel, Instant clickedAt) {
    }

    /** One row of {@code placement_daily}, summed over channels. */
    public record DayRow(UUID placementId, LocalDate day, long impressions, long clicks, long leads) {
    }

    public enum Counter {
        IMPRESSIONS("impressions"),
        CLICKS("clicks"),
        LEADS("leads");

        private final String column;

        Counter(String column) {
            this.column = column;
        }
    }

    private final JdbcClient jdbc;

    public PromotionStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** The de-duplication insert: true only the first time a card's event is seen in a page view. */
    public boolean markSeen(UUID pageViewId, UUID placementId, int slot, String type, Instant at) {
        return jdbc.sql("""
                INSERT INTO promotion_seen (page_view_id, placement_id, slot, type, seen_at)
                VALUES (:pageView, :placement, :slot, :type, :at)
                ON CONFLICT DO NOTHING
                """)
                .param("pageView", pageViewId)
                .param("placement", placementId)
                .param("slot", (short) Math.max(0, Math.min(slot, Short.MAX_VALUE)))
                .param("type", type)
                .param("at", timestamp(at))
                .update() == 1;
    }

    public void add(UUID placementId, LocalDate day, String channel, UUID listingId, Counter counter) {
        String column = counter.column;
        jdbc.sql("""
                INSERT INTO placement_daily (placement_id, day, channel, listing_id, %1$s)
                VALUES (:placement, :day, :channel, :listing, 1)
                ON CONFLICT (placement_id, day, channel) DO UPDATE SET %1$s = placement_daily.%1$s + 1
                """.formatted(column))
                .param("placement", placementId)
                .param("day", day)
                .param("channel", channel)
                .param("listing", listingId)
                .update();
    }

    /** Serialises click intake per token for the rest of the transaction, so a double click counts once. */
    public void lockToken(String tokenHash) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:hash, 0))")
                .param("hash", tokenHash)
                .query((rs, row) -> 1)
                .list();
    }

    public boolean countedClickSince(String tokenHash, Instant since) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM promotion_clicks
                               WHERE token_hash = :hash AND counted AND clicked_at > :since)
                """)
                .param("hash", tokenHash)
                .param("since", timestamp(since))
                .query(Boolean.class)
                .single();
    }

    public void recordClick(String tokenHash, UUID placementId, UUID listingId, String channel, Instant at,
            boolean counted) {
        jdbc.sql("""
                INSERT INTO promotion_clicks (token_hash, placement_id, listing_id, channel, clicked_at, counted)
                VALUES (:hash, :placement, :listing, :channel, :at, :counted)
                """)
                .param("hash", tokenHash)
                .param("placement", placementId)
                .param("listing", listingId)
                .param("channel", channel)
                .param("at", timestamp(at))
                .param("counted", counted)
                .update();
    }

    /** The latest click with this token taken in between {@code from} and {@code to}. */
    public Optional<RecordedClick> latestClick(String tokenHash, Instant from, Instant to) {
        return jdbc.sql("""
                SELECT placement_id, listing_id, channel, clicked_at FROM promotion_clicks
                WHERE token_hash = :hash AND clicked_at >= :from AND clicked_at <= :to
                ORDER BY clicked_at DESC
                LIMIT 1
                """)
                .param("hash", tokenHash)
                .param("from", timestamp(from))
                .param("to", timestamp(to))
                .query((rs, row) -> new RecordedClick(rs.getObject("placement_id", UUID.class),
                        rs.getObject("listing_id", UUID.class), rs.getString("channel"),
                        rs.getObject("clicked_at", OffsetDateTime.class).toInstant()))
                .optional();
    }

    public boolean markEventKey(String dedupeKey) {
        return jdbc.sql("INSERT INTO promotion_event_keys (dedupe_key) VALUES (:key) ON CONFLICT DO NOTHING")
                .param("key", dedupeKey)
                .update() == 1;
    }

    public boolean markLead(UUID leadId, UUID placementId, LocalDate day) {
        return jdbc.sql("""
                INSERT INTO promotion_leads (lead_id, placement_id, day) VALUES (:lead, :placement, :day)
                ON CONFLICT DO NOTHING
                """)
                .param("lead", leadId)
                .param("placement", placementId)
                .param("day", day)
                .update() == 1;
    }

    public Optional<ListingState> listing(UUID listingId) {
        return jdbc.sql("SELECT owner_id, status, ref, slug, city_slug FROM listing_facts WHERE listing_id = :id")
                .param("id", listingId)
                .query((rs, row) -> new ListingState(rs.getObject("owner_id", UUID.class), rs.getString("status"),
                        rs.getString("ref"), rs.getString("slug"), rs.getString("city_slug")))
                .optional();
    }

    public List<DayRow> days(List<UUID> placementIds, LocalDate from, LocalDate to) {
        return jdbc.sql("""
                SELECT placement_id, day, sum(impressions) AS impressions, sum(clicks) AS clicks, sum(leads) AS leads
                FROM placement_daily
                WHERE placement_id = ANY(:ids) AND day BETWEEN :from AND :to
                GROUP BY placement_id, day
                """)
                .param("ids", placementIds.toArray(UUID[]::new))
                .param("from", from)
                .param("to", to)
                .query((rs, row) -> new DayRow(rs.getObject("placement_id", UUID.class),
                        rs.getObject("day", LocalDate.class), rs.getLong("impressions"), rs.getLong("clicks"),
                        rs.getLong("leads")))
                .list();
    }

    /** The promoted listing of each placement that has been counted at all. */
    public Optional<UUID> listingOf(UUID placementId) {
        return jdbc.sql("SELECT listing_id FROM placement_daily WHERE placement_id = :id LIMIT 1")
                .param("id", placementId)
                .query(UUID.class)
                .optional();
    }

    /**
     * Whether the listing could be served on each day: the latest status day on
     * or before it; a day before any status is known counts as eligible.
     */
    public List<LocalDate> ineligibleDays(UUID listingId, LocalDate from, LocalDate to) {
        return jdbc.sql("""
                SELECT d::date AS day
                FROM generate_series(CAST(:from AS date), CAST(:to AS date), interval '1 day') AS d
                WHERE (SELECT s.eligible FROM listing_status_days s
                       WHERE s.listing_id = :id AND s.day <= d::date
                       ORDER BY s.day DESC LIMIT 1) IS FALSE
                """)
                .param("id", listingId)
                .param("from", from)
                .param("to", to)
                .query(LocalDate.class)
                .list();
    }

    public int purge(Instant before) {
        OffsetDateTime cutoff = timestamp(before);
        int seen = jdbc.sql("DELETE FROM promotion_seen WHERE seen_at < :cutoff").param("cutoff", cutoff).update();
        int clicks = jdbc.sql("DELETE FROM promotion_clicks WHERE clicked_at < :cutoff").param("cutoff", cutoff)
                .update();
        return seen + clicks;
    }

    /** Redelivery keys are kept longer than page views: Kafka can redeliver days later. */
    public int purgeEventKeys(Instant before) {
        return jdbc.sql("DELETE FROM promotion_event_keys WHERE received_at < :cutoff")
                .param("cutoff", timestamp(before))
                .update();
    }

    private static OffsetDateTime timestamp(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
