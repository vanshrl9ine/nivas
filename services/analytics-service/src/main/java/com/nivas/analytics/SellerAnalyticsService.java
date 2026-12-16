package com.nivas.analytics;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.analytics.dto.AnalyticsDtos.DailyPoint;
import com.nivas.analytics.dto.AnalyticsDtos.FunnelWindow;
import com.nivas.analytics.dto.AnalyticsDtos.ListingAnalytics;
import com.nivas.analytics.dto.AnalyticsDtos.ListingFunnel;
import com.nivas.analytics.dto.AnalyticsDtos.ListingPerformance;
import com.nivas.analytics.dto.AnalyticsDtos.PortfolioOverview;
import com.nivas.analytics.dto.AnalyticsDtos.PriceEstimate;
import com.nivas.analytics.dto.AnalyticsDtos.PricePosition;
import com.nivas.analytics.dto.AnalyticsDtos.ResponseTimeStats;
import com.nivas.common.exception.BadRequestException;
import com.nivas.common.exception.ForbiddenException;
import com.nivas.common.exception.NotFoundException;
import com.nivas.contracts.listing.ListingType;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.contracts.listing.PropertyType;

/**
 * The numbers a seller needs to decide what to do next.
 *
 * <p>Reads run through {@link JdbcClient} rather than JPA. These are aggregate
 * queries over date ranges that map onto no entity, and expressing them as
 * projections would obscure what is genuinely simple SQL.
 *
 * <p>Every query reads this service's own tables, which the event listeners
 * keep up to date. The monolith joined properties, leads and placements here;
 * that is exactly the cross-domain join a service split cannot keep, and
 * keeping it as N synchronous calls per dashboard load would have made the
 * dashboard as fragile as the least available of three services.
 */
@Service
public class SellerAnalyticsService {

    private static final int TOP_LISTINGS = 5;

    /** The two windows a funnel is shown for: this week, and this month. */
    static final List<Integer> FUNNEL_WINDOWS = List.of(7, 30);

    private final JdbcClient jdbc;
    private final ListingFacts listings;
    private final MarketComparisonService marketComparison;
    private final AnalyticsProperties properties;

    public SellerAnalyticsService(JdbcClient jdbc, ListingFacts listings, MarketComparisonService marketComparison,
            AnalyticsProperties properties) {
        this.jdbc = jdbc;
        this.listings = listings;
        this.marketComparison = marketComparison;
        this.properties = properties;
    }

    @Transactional(readOnly = true)
    public PortfolioOverview overview(UUID ownerId, int days) {
        LocalDate today = properties.today();
        LocalDate from = today.minusDays(days - 1L);
        // The equivalent window immediately before, so every figure has something
        // to be compared against.
        LocalDate previousFrom = from.minusDays(days);

        long activeListings = listings.countByOwnerAndStatus(ownerId, PropertyStatus.ACTIVE);
        long draftListings = listings.countByOwnerAndStatus(ownerId, PropertyStatus.DRAFT);

        /*
         * The snapshot's view_count is listing-service's running total, but it
         * only travels with a listing change, so it lags. The daily table is
         * fresh but starts when this service first saw the listing. The larger
         * of the two is never wrong by more than either alone.
         */
        long totalViews = scalar("""
                SELECT coalesce(sum(greatest(f.view_count, coalesce(d.views, 0))), 0)
                FROM listing_facts f
                LEFT JOIN (
                    SELECT listing_id, sum(views) AS views FROM listing_view_daily
                    WHERE owner_id = :ownerId GROUP BY listing_id
                ) d ON d.listing_id = f.listing_id
                WHERE f.owner_id = :ownerId
                """, Map.of("ownerId", ownerId));

        long viewsInPeriod = sumDaily("listing_view_daily", "views", ownerId, null, from, today);
        long viewsBefore = sumDaily("listing_view_daily", "views", ownerId, null, previousFrom, from.minusDays(1));

        long leadsInPeriod = sumDaily("listing_lead_daily", "leads", ownerId, null, from, today);
        long leadsBefore = sumDaily("listing_lead_daily", "leads", ownerId, null, previousFrom, from.minusDays(1));

        return new PortfolioOverview(
                (int) activeListings,
                (int) draftListings,
                totalViews,
                viewsInPeriod,
                viewsBefore,
                percentChange(viewsBefore, viewsInPeriod),
                leadsInPeriod,
                leadsBefore,
                percentChange(leadsBefore, leadsInPeriod),
                conversion(viewsInPeriod, leadsInPeriod),
                series(ownerId, null, from, today),
                listingPerformance(ownerId, from, today, "views DESC", TOP_LISTINGS),
                // Live listings that people are seeing and nobody is enquiring
                // about — the ones whose price or photos are the problem.
                listingPerformance(ownerId, from, today, "leads ASC, views DESC", TOP_LISTINGS));
    }

    @Transactional(readOnly = true)
    public ListingAnalytics forListing(UUID listingId, UUID ownerId, int days) {
        ListingFact listing = ownedListing(listingId, ownerId);

        LocalDate today = properties.today();
        LocalDate from = today.minusDays(days - 1L);

        long viewsInPeriod = sumDaily("listing_view_daily", "views", ownerId, listingId, from, today);

        Map<String, Long> leadsByStatus = new LinkedHashMap<>();
        jdbc.sql("""
                SELECT status, count(*) AS total FROM lead_facts
                WHERE listing_id = :listingId GROUP BY status ORDER BY status
                """)
                .param("listingId", listingId)
                .query((rs, rowNum) -> Map.entry(rs.getString("status"), rs.getLong("total")))
                .list()
                .forEach(entry -> leadsByStatus.put(entry.getKey(), entry.getValue()));

        long leads = leadsByStatus.values().stream().mapToLong(Long::longValue).sum();
        long allTimeDailyViews = sumDaily("listing_view_daily", "views", ownerId, listingId,
                LocalDate.of(2000, 1, 1), today);

        return new ListingAnalytics(
                listingId,
                listing.title(),
                listing.status(),
                Math.max(listing.viewCount(), allTimeDailyViews),
                viewsInPeriod,
                leads,
                leadsByStatus,
                conversion(viewsInPeriod, leads),
                series(ownerId, listingId, from, today),
                marketComparison.compare(listing),
                marketComparison.pricePosition(listing));
    }

    /** One listing's views, leads and responses over the last 7 and 30 days. */
    @Transactional(readOnly = true)
    public ListingFunnel funnel(UUID listingId, UUID ownerId) {
        ListingFact listing = ownedListing(listingId, ownerId);
        LocalDate today = properties.today();

        List<FunnelWindow> windows = FUNNEL_WINDOWS.stream()
                .map(days -> {
                    LocalDate from = today.minusDays(days - 1L);
                    long views = sumDaily("listing_view_daily", "views", ownerId, listingId, from, today);
                    long leads = sumDaily("listing_lead_daily", "leads", ownerId, listingId, from, today);
                    long responded = scalar("""
                            SELECT count(*) FROM lead_facts
                            WHERE listing_id = :listingId AND first_responded_at IS NOT NULL
                              AND created_at >= :since
                            """, Map.of("listingId", listingId, "since", startOf(from)));
                    return window(days, views, leads, responded);
                })
                .toList();

        return new ListingFunnel(listingId, listing.title(), listing.status(), windows);
    }

    /**
     * The funnel for every listing a seller has, over one window, busiest first.
     * Drafts are left out: nobody can see them, so their zeroes are not news.
     */
    @Transactional(readOnly = true)
    public List<ListingFunnel> funnels(UUID ownerId, int days) {
        LocalDate today = properties.today();
        LocalDate from = today.minusDays(days - 1L);

        // Separate subqueries for the same reason as listingPerformance below:
        // joining views and leads directly would multiply them together.
        return jdbc.sql("""
                SELECT f.listing_id, f.title, f.status,
                       coalesce(v.views, 0) AS views,
                       coalesce(l.leads, 0) AS leads,
                       coalesce(r.responded, 0) AS responded
                FROM listing_facts f
                LEFT JOIN (
                    SELECT listing_id, sum(views) AS views FROM listing_view_daily
                    WHERE owner_id = :ownerId AND day BETWEEN :from AND :to GROUP BY listing_id
                ) v ON v.listing_id = f.listing_id
                LEFT JOIN (
                    SELECT listing_id, sum(leads) AS leads FROM listing_lead_daily
                    WHERE owner_id = :ownerId AND day BETWEEN :from AND :to GROUP BY listing_id
                ) l ON l.listing_id = f.listing_id
                LEFT JOIN (
                    SELECT listing_id, count(*) AS responded FROM lead_facts
                    WHERE owner_id = :ownerId AND created_at >= :since AND first_responded_at IS NOT NULL
                    GROUP BY listing_id
                ) r ON r.listing_id = f.listing_id
                WHERE f.owner_id = :ownerId AND f.status <> 'DRAFT'
                ORDER BY views DESC, leads DESC, f.listing_id
                """)
                .param("ownerId", ownerId)
                .param("from", from)
                .param("to", today)
                .param("since", startOf(from))
                .query((rs, rowNum) -> new ListingFunnel(
                        rs.getObject("listing_id", UUID.class),
                        rs.getString("title"),
                        PropertyStatus.valueOf(rs.getString("status")),
                        List.of(window(days, rs.getLong("views"), rs.getLong("leads"), rs.getLong("responded")))))
                .list();
    }

    /** How quickly the seller answers enquiries made in the window. */
    @Transactional(readOnly = true)
    public ResponseTimeStats responseTime(UUID ownerId, int days) {
        LocalDate from = properties.today().minusDays(days - 1L);
        List<Duration> times = jdbc.sql("""
                SELECT created_at, first_responded_at FROM lead_facts
                WHERE owner_id = :ownerId AND created_at >= :since
                """)
                .param("ownerId", ownerId)
                .param("since", startOf(from))
                .query((rs, rowNum) -> {
                    Timestamp created = rs.getTimestamp("created_at");
                    Timestamp responded = rs.getTimestamp("first_responded_at");
                    return responded == null ? null
                            : Duration.between(created.toInstant(), responded.toInstant());
                })
                .list();
        return ResponseTimes.summarise(days, times);
    }

    @Transactional(readOnly = true)
    public PricePosition pricePosition(UUID listingId, UUID ownerId) {
        return marketComparison.pricePosition(ownedListing(listingId, ownerId));
    }

    @Transactional(readOnly = true)
    public PriceEstimate priceEstimate(String city, UUID localityId, PropertyType propertyType, Short bedrooms,
            ListingType listingType, int areaSqft) {
        if (city == null || city.isBlank()) {
            throw new BadRequestException("city is required");
        }
        return marketComparison.estimate(city.trim(), localityId, propertyType.name(), bedrooms,
                listingType.name(), areaSqft);
    }

    // -- queries -------------------------------------------------------------

    /**
     * Ownership is checked here rather than trusted from the path: views and
     * enquiry counts are commercially sensitive, and knowing which of a rival's
     * listings is drawing interest is worth money.
     */
    private ListingFact ownedListing(UUID listingId, UUID ownerId) {
        ListingFact listing = listings.find(listingId)
                .orElseThrow(() -> NotFoundException.of("Listing", listingId));
        if (!listing.isOwnedBy(ownerId)) {
            throw new ForbiddenException("You can only see analytics for your own listings");
        }
        return listing;
    }

    /** Sum of a daily counter for an owner, optionally narrowed to one listing. */
    private long sumDaily(String table, String column, UUID ownerId, UUID listingId, LocalDate from, LocalDate to) {
        // Table and column come from the fixed literals above, never from input.
        String sql = "SELECT coalesce(sum(" + column + "), 0) FROM " + table
                + " WHERE owner_id = :ownerId AND day BETWEEN :from AND :to"
                + (listingId == null ? "" : " AND listing_id = :listingId");
        Map<String, Object> params = new HashMap<>(Map.of("ownerId", ownerId, "from", from, "to", to));
        if (listingId != null) {
            params.put("listingId", listingId);
        }
        return scalar(sql, params);
    }

    private List<DailyPoint> series(UUID ownerId, UUID listingId, LocalDate from, LocalDate to) {
        Map<LocalDate, Long> views = daily("listing_view_daily", "views", ownerId, listingId, from, to);
        Map<LocalDate, Long> leads = daily("listing_lead_daily", "leads", ownerId, listingId, from, to);
        return fillGaps(views, leads, from, to);
    }

    private Map<LocalDate, Long> daily(String table, String column, UUID ownerId, UUID listingId,
            LocalDate from, LocalDate to) {
        String sql = "SELECT day, sum(" + column + ") AS total FROM " + table
                + " WHERE owner_id = :ownerId AND day BETWEEN :from AND :to"
                + (listingId == null ? "" : " AND listing_id = :listingId")
                + " GROUP BY day";
        var spec = jdbc.sql(sql).param("ownerId", ownerId).param("from", from).param("to", to);
        if (listingId != null) {
            spec = spec.param("listingId", listingId);
        }
        Map<LocalDate, Long> byDay = new HashMap<>();
        spec.query((rs, rowNum) -> Map.entry(rs.getObject("day", LocalDate.class), rs.getLong("total")))
                .list()
                .forEach(entry -> byDay.put(entry.getKey(), entry.getValue()));
        return byDay;
    }

    private List<ListingPerformance> listingPerformance(UUID ownerId, LocalDate from, LocalDate to,
            String order, int limit) {
        /*
         * Views and leads are counted in separate subqueries rather than joined
         * directly. Joining both to the listing multiplies them together — the
         * same Cartesian trap that inflated the detail payload earlier — and the
         * numbers would be silently, plausibly wrong.
         */
        String sql = """
                SELECT f.listing_id, f.title, f.status, f.city, f.price, f.verified,
                       coalesce(v.views, 0) AS views,
                       coalesce(l.leads, 0) AS leads
                FROM listing_facts f
                LEFT JOIN (
                    SELECT listing_id, sum(views) AS views FROM listing_view_daily
                    WHERE owner_id = :ownerId AND day BETWEEN :from AND :to GROUP BY listing_id
                ) v ON v.listing_id = f.listing_id
                LEFT JOIN (
                    SELECT listing_id, sum(leads) AS leads FROM listing_lead_daily
                    WHERE owner_id = :ownerId AND day BETWEEN :from AND :to GROUP BY listing_id
                ) l ON l.listing_id = f.listing_id
                WHERE f.owner_id = :ownerId AND f.status = 'ACTIVE'
                ORDER BY %s, f.listing_id
                LIMIT :limit
                """.formatted(order);

        return jdbc.sql(sql)
                .param("ownerId", ownerId)
                .param("from", from)
                .param("to", to)
                .param("limit", limit)
                .query((rs, rowNum) -> {
                    long views = rs.getLong("views");
                    long leads = rs.getLong("leads");
                    return new ListingPerformance(
                            rs.getObject("listing_id", UUID.class),
                            rs.getString("title"),
                            PropertyStatus.valueOf(rs.getString("status")),
                            rs.getString("city"),
                            rs.getBigDecimal("price"),
                            views,
                            leads,
                            conversion(views, leads),
                            rs.getBoolean("verified"));
                })
                .list();
    }

    private long scalar(String sql, Map<String, Object> params) {
        var spec = jdbc.sql(sql);
        for (Map.Entry<String, Object> entry : params.entrySet()) {
            spec = spec.param(entry.getKey(), entry.getValue());
        }
        return spec.query(Long.class).optional().orElse(0L);
    }

    /** Midnight at the start of {@code day}, in the analytics zone, as a bindable timestamp. */
    private OffsetDateTime startOf(LocalDate day) {
        Instant instant = day.atStartOfDay(properties.zone()).toInstant();
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    // -- shaping -------------------------------------------------------------

    static FunnelWindow window(int days, long views, long leads, long responded) {
        return new FunnelWindow(days, views, leads, responded, conversion(views, leads),
                ResponseTimes.percent(responded, leads));
    }

    /**
     * Inserts zeroes for days with no views.
     *
     * <p>Without this a chart silently draws a straight line between two
     * distant points, which reads as steady traffic on days that had none.
     */
    static List<DailyPoint> fillGaps(Map<LocalDate, Long> views, Map<LocalDate, Long> leads, LocalDate from,
            LocalDate to) {
        List<DailyPoint> filled = new ArrayList<>();
        for (LocalDate day = from; !day.isAfter(to); day = day.plusDays(1)) {
            filled.add(new DailyPoint(day, views.getOrDefault(day, 0L), leads.getOrDefault(day, 0L)));
        }
        return filled;
    }

    /**
     * Leads per hundred views. Null rather than zero when nobody has looked yet,
     * and null when there are more leads than views: enquiries can arrive without
     * a recorded view (a shared link, an app that skips the view beacon), and
     * "250 per 100 views" would be a wrong number rather than a rate.
     */
    static Double conversion(long views, long leads) {
        if (views <= 0 || leads > views) {
            return null;
        }
        return BigDecimal.valueOf(leads * 100.0 / views)
                .setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    /** Null when there is no baseline — "up 100%" from zero is not information. */
    static Double percentChange(long before, long now) {
        if (before <= 0) {
            return null;
        }
        return BigDecimal.valueOf((now - before) * 100.0 / before)
                .setScale(1, RoundingMode.HALF_UP).doubleValue();
    }
}
