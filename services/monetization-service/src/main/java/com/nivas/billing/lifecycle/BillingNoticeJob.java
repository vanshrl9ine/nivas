package com.nivas.billing.lifecycle;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import com.nivas.analytics.AnalyticsStatsClient;
import com.nivas.analytics.AnalyticsStatsClient.DayStats;
import com.nivas.analytics.AnalyticsStatsClient.PlacementStats;
import com.nivas.listingref.ListingRef;
import com.nivas.listingref.ListingRefRepository;
import com.nivas.placement.PlacementService;

/**
 * Finds the billing notices that are due and requests them through
 * {@link BillingNotices} (BE2-22). Runs on {@link BillingExpiryJob}'s tick,
 * and {@code plan-expiry} on demand outside production (T-27).
 *
 * <ul>
 * <li>{@code billing.plan_expiring}: a paid plan ending within
 * {@link #PLAN_NOTICE}, once per expiry date (a renewal moves the date and
 * earns a new notice before the new end).</li>
 * <li>{@code billing.boost_started}: a booking's slots once they run, one
 * notice per order and listing. Started more than {@link #START_GRACE} ago
 * and never announced (a deploy over old bookings) stays quiet.</li>
 * <li>{@code billing.boost_ended}: slots that expired or were released after
 * they ran, one notice per order and listing, with what they delivered
 * (F-08). When analytics cannot answer, the notice waits a day for the
 * figures and then goes without them. A moved slot has not ended: it runs on
 * in the listing it moved to.</li>
 * </ul>
 */
@Component
public class BillingNoticeJob {

    static final Duration PLAN_NOTICE = Duration.ofDays(7);
    static final int START_GRACE = 2;
    static final int END_GRACE = 14;
    private static final int BATCH = 500;
    private static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");

    private static final Logger log = LoggerFactory.getLogger(BillingNoticeJob.class);

    private final JdbcClient jdbc;
    private final BillingNotices notices;
    private final PlacementService placements;
    private final ListingRefRepository listings;
    private final AnalyticsStatsClient analytics;
    private final Clock clock;

    public BillingNoticeJob(JdbcClient jdbc, BillingNotices notices, PlacementService placements,
            ListingRefRepository listings, AnalyticsStatsClient analytics, Clock clock) {
        this.jdbc = jdbc;
        this.notices = notices;
        this.placements = placements;
        this.listings = listings;
        this.analytics = analytics;
        this.clock = clock;
    }

    /** Everything due; a failure in one kind does not stop the others. */
    public void run() {
        for (Runnable kind : List.<Runnable>of(this::plansExpiring, this::boostsStarted, this::boostsEnded)) {
            try {
                kind.run();
            } catch (RuntimeException e) {
                log.warn("Billing notice sweep failed; will retry next tick: {}", e.toString());
            }
        }
    }

    /** @return how many plan_expiring notices were requested */
    public int plansExpiring() {
        Instant now = clock.instant();
        List<DueSubscription> due = jdbc.sql("""
                SELECT s.id, s.user_id, s.expires_at, p.code, p.name
                FROM subscriptions s JOIN packages p ON p.id = s.package_id
                WHERE s.status = 'ACTIVE' AND p.price_paise > 0
                  AND s.expires_at > :now AND s.expires_at <= :horizon
                  AND NOT EXISTS (SELECT 1 FROM billing_notices n WHERE n.notice_key =
                      'plan_expiring:' || s.id || ':' || floor(extract(epoch FROM s.expires_at))::bigint)
                ORDER BY s.expires_at
                LIMIT :batch
                """)
                .param("now", java.sql.Timestamp.from(now))
                .param("horizon", java.sql.Timestamp.from(now.plus(PLAN_NOTICE)))
                .param("batch", BATCH)
                .query((rs, n) -> new DueSubscription(rs.getObject("id", UUID.class),
                        rs.getObject("user_id", UUID.class), rs.getTimestamp("expires_at").toInstant(),
                        rs.getString("code"), rs.getString("name")))
                .list();
        int sent = 0;
        for (DueSubscription s : due) {
            Map<String, String> params = new LinkedHashMap<>();
            params.put("packageName", s.packageName());
            params.put("packageCode", s.packageCode());
            params.put("expiresOn", LocalDate.ofInstant(s.expiresAt(), INDIA).toString());
            params.put("url", "/pricing");
            if (notices.send(List.of("plan_expiring:" + s.id() + ":" + s.expiresAt().getEpochSecond()),
                    BillingNotices.PLAN_EXPIRING, s.userId(), params)) {
                sent++;
            }
        }
        return sent;
    }

    /** @return how many boost_started notices were requested */
    public int boostsStarted() {
        LocalDate today = placements.today();
        List<Slot> started = jdbc.sql("""
                SELECT p.id, p.order_id, p.property_id, p.surface, p.starts_on, p.ends_on, p.released_on,
                       o.user_id, s.name AS surface_name
                FROM placements p
                JOIN orders o ON o.id = p.order_id
                JOIN placement_surfaces s ON s.code = p.surface
                WHERE p.status = 'ACTIVE' AND p.moved_from IS NULL
                  AND p.starts_on <= :today AND p.starts_on >= :since
                  AND NOT EXISTS (SELECT 1 FROM billing_notices n WHERE n.notice_key = 'boost_started:' || p.id)
                ORDER BY p.order_id, p.surface
                LIMIT :batch
                """)
                .param("today", today)
                .param("since", today.minusDays(START_GRACE))
                .param("batch", BATCH)
                .query(BillingNoticeJob::slot)
                .list();
        int sent = 0;
        for (List<Slot> booking : byBooking(started)) {
            Slot first = booking.getFirst();
            Map<String, String> params = listingParams(first);
            params.put("surface", surfaceNames(booking));
            params.put("surfaces", booking.stream().map(Slot::surface).distinct().collect(Collectors.joining(",")));
            params.put("startsOn", first.startsOn().toString());
            params.put("endsOn", first.endsOn().toString());
            if (notices.send(keys("boost_started:", booking), BillingNotices.BOOST_STARTED, first.userId(), params)) {
                sent++;
            }
        }
        return sent;
    }

    /** @return how many boost_ended notices were requested */
    public int boostsEnded() {
        LocalDate today = placements.today();
        List<Slot> ended = jdbc.sql("""
                SELECT p.id, p.order_id, p.property_id, p.surface, p.starts_on, p.ends_on, p.released_on,
                       o.user_id, s.name AS surface_name
                FROM placements p
                JOIN orders o ON o.id = p.order_id
                JOIN placement_surfaces s ON s.code = p.surface
                WHERE ((p.status = 'EXPIRED' AND p.ends_on >= :since)
                       OR (p.status = 'RELEASED' AND p.released_on >= :since AND p.released_on > p.starts_on))
                  AND NOT EXISTS (SELECT 1 FROM billing_notices n WHERE n.notice_key = 'boost_ended:' || p.id)
                ORDER BY p.order_id, p.surface
                LIMIT :batch
                """)
                .param("since", today.minusDays(END_GRACE))
                .param("batch", BATCH)
                .query(BillingNoticeJob::slot)
                .list();
        int sent = 0;
        for (List<Slot> booking : byBooking(ended)) {
            LocalDate from = booking.stream().map(Slot::startsOn).min(LocalDate::compareTo).orElseThrow();
            LocalDate to = booking.stream().map(Slot::lastDay).max(LocalDate::compareTo).orElseThrow();
            Optional<List<PlacementStats>> figures = analytics.stats(
                    booking.stream().map(Slot::id).toList(), from, to);
            if (figures.isEmpty() && !to.isBefore(today.minusDays(1))) {
                // Analytics is not answering; give it a day before sending without the figures.
                continue;
            }
            Slot first = booking.getFirst();
            Map<String, String> params = listingParams(first);
            params.put("surface", surfaceNames(booking));
            params.put("surfaces", booking.stream().map(Slot::surface).distinct().collect(Collectors.joining(",")));
            params.put("endedOn", to.plusDays(1).toString());
            figures.ifPresent(stats -> params.putAll(totals(booking, stats)));
            if (notices.send(keys("boost_ended:", booking), BillingNotices.BOOST_ENDED, first.userId(), params)) {
                sent++;
            }
        }
        return sent;
    }

    /** Impressions, clicks and leads over the days each slot ran, summed. */
    static Map<String, String> totals(List<Slot> booking, List<PlacementStats> stats) {
        Map<UUID, Slot> byId = new HashMap<>();
        booking.forEach(slot -> byId.put(slot.id(), slot));
        long impressions = 0;
        long clicks = 0;
        long leads = 0;
        for (PlacementStats placement : stats) {
            Slot slot = byId.get(placement.placementId());
            if (slot == null) {
                continue;
            }
            for (DayStats day : placement.days()) {
                if (day.day().isBefore(slot.startsOn()) || day.day().isAfter(slot.lastDay())) {
                    continue;
                }
                impressions += day.impressions();
                clicks += day.clicks();
                leads += day.leads();
            }
        }
        return Map.of("impressions", String.valueOf(impressions), "clicks", String.valueOf(clicks),
                "leads", String.valueOf(leads));
    }

    private Map<String, String> listingParams(Slot slot) {
        Optional<ListingRef> listing = listings.findById(slot.listingId());
        Map<String, String> params = new LinkedHashMap<>();
        params.put("listingTitle", listing.map(ListingRef::getTitle).filter(t -> !t.isBlank()).orElse("your listing"));
        params.put("listingId", slot.listingId().toString());
        listing.map(ListingRef::getRef).ifPresent(ref -> params.put("ref", ref));
        params.put("orderId", slot.orderId().toString());
        params.put("url", "/dashboard/orders/" + slot.orderId());
        return params;
    }

    private static String surfaceNames(List<Slot> booking) {
        List<String> names = booking.stream().map(Slot::surfaceName).distinct().toList();
        if (names.size() == 1) {
            return names.getFirst();
        }
        return String.join(", ", names.subList(0, names.size() - 1)) + " and " + names.getLast();
    }

    private static List<String> keys(String prefix, List<Slot> booking) {
        return booking.stream().map(slot -> prefix + slot.id()).toList();
    }

    /** Slots grouped by order and listing, in the order found. */
    private static List<List<Slot>> byBooking(List<Slot> slots) {
        Map<String, List<Slot>> groups = new LinkedHashMap<>();
        slots.forEach(slot -> groups.computeIfAbsent(slot.orderId() + "/" + slot.listingId(),
                k -> new ArrayList<>()).add(slot));
        return List.copyOf(groups.values());
    }

    private static Slot slot(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        java.sql.Date released = rs.getDate("released_on");
        return new Slot(rs.getObject("id", UUID.class), rs.getObject("order_id", UUID.class),
                rs.getObject("property_id", UUID.class), rs.getObject("user_id", UUID.class),
                rs.getString("surface"), rs.getString("surface_name"), rs.getDate("starts_on").toLocalDate(),
                rs.getDate("ends_on").toLocalDate(), released == null ? null : released.toLocalDate());
    }

    record DueSubscription(UUID id, UUID userId, Instant expiresAt, String packageCode, String packageName) {
    }

    /** One booked slot; {@code endsOn} is exclusive, as booked. */
    record Slot(UUID id, UUID orderId, UUID listingId, UUID userId, String surface, String surfaceName,
            LocalDate startsOn, LocalDate endsOn, LocalDate releasedOn) {

        /** The last day it ran: the day before its release, else its last booked day. */
        LocalDate lastDay() {
            return (releasedOn != null && releasedOn.isBefore(endsOn) ? releasedOn : endsOn).minusDays(1);
        }
    }
}
