package com.nivas.analytics.digest;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.nivas.analytics.AnalyticsProperties;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.NotificationRequested;
import com.nivas.contracts.events.Topics;
import com.nivas.messaging.OutboxRecorder;

import tools.jackson.databind.ObjectMapper;

/**
 * The weekly seller digest (BE2-28, F-47): every Monday at 09:00 IST, one
 * {@code seller.weekly_digest} per seller whose listings had any views or
 * leads in the Monday-to-Sunday week before. A seller with none is skipped.
 *
 * <p>Each seller's digest is recorded in {@code weekly_digests} in the same
 * transaction as its outbox command, so a rerun for the same week (a second
 * replica, the admin trigger) requests nothing more. Params hold only the
 * seller's own figures and listing titles and refs: nothing about who viewed
 * or enquired.
 */
@Component
public class WeeklyDigestJob {

    public static final String TEMPLATE = "seller.weekly_digest";
    /** The most listings one digest lists, busiest first; the totals cover them all. */
    static final int MAX_LISTINGS = 10;

    private static final Logger log = LoggerFactory.getLogger(WeeklyDigestJob.class);

    private final JdbcClient jdbc;
    private final OutboxRecorder outbox;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;
    private final AnalyticsProperties settings;
    private final Clock clock;
    private final boolean scheduled;

    public WeeklyDigestJob(JdbcClient jdbc, OutboxRecorder outbox, PlatformTransactionManager transactionManager,
            ObjectMapper json, AnalyticsProperties settings, Clock clock,
            @Value("${nivas.analytics.digest.enabled:true}") boolean scheduled) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.transactions = new TransactionTemplate(transactionManager);
        this.json = json;
        this.settings = settings;
        this.clock = clock;
        this.scheduled = scheduled;
    }

    /** One listing's week. */
    record ListingWeek(UUID ownerId, UUID listingId, String title, String ref, long views, long enquiries,
            long reveals) {

        long leads() {
            return enquiries + reveals;
        }
    }

    @Scheduled(cron = "${nivas.analytics.digest.cron:0 0 9 * * MON}", zone = "${nivas.analytics.zone:Asia/Kolkata}")
    public void scheduledRun() {
        if (scheduled) {
            run(lastWeek());
        }
    }

    /** The Monday of the last full week, in the analytics zone. */
    public LocalDate lastWeek() {
        return LocalDate.now(clock.withZone(settings.zone()))
                .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).minusWeeks(1);
    }

    /**
     * Requests the digest of the week starting {@code weekStart} (a Monday)
     * for every seller with activity that week and none yet.
     *
     * @return how many digests this call requested
     */
    public int run(LocalDate weekStart) {
        if (weekStart.getDayOfWeek() != DayOfWeek.MONDAY) {
            throw new IllegalArgumentException("A digest week starts on a Monday");
        }
        Map<UUID, List<ListingWeek>> bySeller = new LinkedHashMap<>();
        for (ListingWeek row : week(weekStart)) {
            bySeller.computeIfAbsent(row.ownerId(), owner -> new ArrayList<>()).add(row);
        }
        int sent = 0;
        for (Map.Entry<UUID, List<ListingWeek>> seller : bySeller.entrySet()) {
            try {
                if (Boolean.TRUE.equals(transactions.execute(
                        status -> request(seller.getKey(), weekStart, seller.getValue())))) {
                    sent++;
                }
            } catch (RuntimeException e) {
                log.warn("Weekly digest for seller {} not requested: {}", seller.getKey(), e.toString());
            }
        }
        log.info("Weekly digest for the week of {}: {} requested, {} sellers active", weekStart, sent,
                bySeller.size());
        return sent;
    }

    /** Every listing with a view or a lead in the week, with its seller. */
    List<ListingWeek> week(LocalDate weekStart) {
        LocalDate weekEnd = weekStart.plusDays(7);
        return jdbc.sql("""
                WITH v AS (
                    SELECT listing_id, max(owner_id::text)::uuid AS owner_id, sum(views) AS views
                    FROM listing_view_daily WHERE day >= :start AND day < :end
                    GROUP BY listing_id
                ), l AS (
                    SELECT listing_id, max(owner_id::text)::uuid AS owner_id,
                           count(*) FILTER (WHERE coalesce(source, 'ENQUIRY') <> 'CONTACT_REVEAL') AS enquiries,
                           count(*) FILTER (WHERE source = 'CONTACT_REVEAL') AS reveals
                    FROM lead_facts WHERE created_at >= :from AND created_at < :to
                    GROUP BY listing_id
                )
                SELECT coalesce(v.listing_id, l.listing_id) AS listing_id,
                       coalesce(v.owner_id, l.owner_id) AS owner_id,
                       f.title, f.ref,
                       coalesce(v.views, 0) AS views,
                       coalesce(l.enquiries, 0) AS enquiries,
                       coalesce(l.reveals, 0) AS reveals
                FROM v FULL JOIN l ON l.listing_id = v.listing_id
                LEFT JOIN listing_facts f ON f.listing_id = coalesce(v.listing_id, l.listing_id)
                WHERE coalesce(v.views, 0) + coalesce(l.enquiries, 0) + coalesce(l.reveals, 0) > 0
                ORDER BY owner_id, listing_id
                """)
                .param("start", weekStart)
                .param("end", weekEnd)
                .param("from", Timestamp.from(weekStart.atStartOfDay(settings.zone()).toInstant()))
                .param("to", Timestamp.from(weekEnd.atStartOfDay(settings.zone()).toInstant()))
                .query((rs, n) -> new ListingWeek(rs.getObject("owner_id", UUID.class),
                        rs.getObject("listing_id", UUID.class), rs.getString("title"), rs.getString("ref"),
                        rs.getLong("views"), rs.getLong("enquiries"), rs.getLong("reveals")))
                .list();
    }

    /** @return whether this call requested the seller's digest (false: already requested) */
    private boolean request(UUID ownerId, LocalDate weekStart, List<ListingWeek> listings) {
        long views = listings.stream().mapToLong(ListingWeek::views).sum();
        long enquiries = listings.stream().mapToLong(ListingWeek::enquiries).sum();
        long reveals = listings.stream().mapToLong(ListingWeek::reveals).sum();
        int claimed = jdbc.sql("""
                INSERT INTO weekly_digests (owner_id, week_start, views, leads, listings)
                VALUES (:owner, :week, :views, :leads, :listings)
                ON CONFLICT (owner_id, week_start) DO NOTHING
                """)
                .param("owner", ownerId)
                .param("week", weekStart)
                .param("views", (int) Math.min(Integer.MAX_VALUE, views))
                .param("leads", (int) Math.min(Integer.MAX_VALUE, enquiries + reveals))
                .param("listings", listings.size())
                .update();
        if (claimed == 0) {
            return false;
        }
        List<Map<String, Object>> busiest = listings.stream()
                .sorted(Comparator.comparingLong((ListingWeek w) -> w.views() + w.leads()).reversed()
                        .thenComparing(w -> w.listingId().toString()))
                .limit(MAX_LISTINGS)
                .map(w -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("title", w.title() == null ? "Your listing" : w.title());
                    item.put("ref", w.ref());
                    item.put("views", w.views());
                    item.put("enquiries", w.enquiries());
                    item.put("reveals", w.reveals());
                    return item;
                })
                .toList();
        Map<String, String> params = new LinkedHashMap<>();
        params.put("weekStart", weekStart.toString());
        params.put("weekEnd", weekStart.plusDays(6).toString());
        params.put("views", Long.toString(views));
        params.put("leads", Long.toString(enquiries + reveals));
        params.put("enquiries", Long.toString(enquiries));
        params.put("reveals", Long.toString(reveals));
        params.put("listingCount", Integer.toString(listings.size()));
        params.put("listings", json.writeValueAsString(busiest));
        params.put("url", "/dashboard");
        String dedupeKey = TEMPLATE + ":" + ownerId + ":" + weekStart;
        outbox.record(Topics.NOTIFICATION, EventTypes.NOTIFICATION_REQUESTED, ownerId.toString(), 0,
                new NotificationRequested(dedupeKey, TEMPLATE, ownerId, null, "EMAIL", params));
        return true;
    }
}
