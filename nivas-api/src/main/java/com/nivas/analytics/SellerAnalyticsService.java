package com.nivas.analytics;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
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
import com.nivas.analytics.dto.AnalyticsDtos.ListingAnalytics;
import com.nivas.analytics.dto.AnalyticsDtos.ListingPerformance;
import com.nivas.analytics.dto.AnalyticsDtos.MarketComparison;
import com.nivas.analytics.dto.AnalyticsDtos.PlacementSummary;
import com.nivas.analytics.dto.AnalyticsDtos.PortfolioOverview;
import com.nivas.catalog.PropertyRepository;
import com.nivas.catalog.domain.Property;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.common.exception.ForbiddenException;
import com.nivas.common.exception.NotFoundException;
import com.nivas.placement.PlacementService;

/**
 * The numbers a seller needs to decide what to do next.
 *
 * <p>Reads run through {@link JdbcClient} rather than JPA. These are aggregate
 * queries over date ranges that map onto no entity, and expressing them as
 * projections would obscure what is genuinely simple SQL.
 */
@Service
public class SellerAnalyticsService {

    private static final int TOP_LISTINGS = 5;

    private final JdbcClient jdbc;
    private final PropertyRepository propertyRepository;
    private final PlacementService placementService;
    private final MarketComparisonService marketComparison;

    public SellerAnalyticsService(JdbcClient jdbc, PropertyRepository propertyRepository,
            PlacementService placementService, MarketComparisonService marketComparison) {
        this.jdbc = jdbc;
        this.propertyRepository = propertyRepository;
        this.placementService = placementService;
        this.marketComparison = marketComparison;
    }

    @Transactional(readOnly = true)
    public PortfolioOverview overview(UUID ownerId, int days) {
        LocalDate today = LocalDate.now();
        LocalDate from = today.minusDays(days - 1L);
        // The equivalent window immediately before, so every figure has something
        // to be compared against.
        LocalDate previousFrom = from.minusDays(days);

        long activeListings = propertyRepository.countByOwnerIdAndStatus(ownerId, PropertyStatus.ACTIVE);
        long draftListings = propertyRepository.countByOwnerIdAndStatus(ownerId, PropertyStatus.DRAFT);

        long totalViews = scalar("""
                SELECT coalesce(sum(view_count), 0) FROM properties WHERE owner_id = :ownerId
                """, Map.of("ownerId", ownerId));

        long viewsInPeriod = viewsBetween(ownerId, from, today);
        long viewsBefore = viewsBetween(ownerId, previousFrom, from.minusDays(1));

        long leadsInPeriod = leadsBetween(ownerId, from, today);
        long leadsBefore = leadsBetween(ownerId, previousFrom, from.minusDays(1));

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
                fillGaps(viewSeries(ownerId, null, from, today), from, today),
                listingPerformance(ownerId, from, today, "views DESC", TOP_LISTINGS),
                // Live listings that people are seeing and nobody is enquiring
                // about — the ones whose price or photos are the problem.
                listingPerformance(ownerId, from, today,
                        "leads ASC, views DESC", TOP_LISTINGS));
    }

    @Transactional(readOnly = true)
    public ListingAnalytics forListing(UUID propertyId, UUID ownerId, int days) {
        Property property = propertyRepository.findById(propertyId)
                .orElseThrow(() -> NotFoundException.of("Listing", propertyId));

        if (!property.isOwnedBy(ownerId)) {
            throw new ForbiddenException("You can only see analytics for your own listings");
        }

        LocalDate today = LocalDate.now();
        LocalDate from = today.minusDays(days - 1L);

        long viewsInPeriod = scalar("""
                SELECT coalesce(sum(views), 0) FROM property_view_daily
                WHERE property_id = :propertyId AND day BETWEEN :from AND :to
                """, Map.of("propertyId", propertyId, "from", from, "to", today));

        Map<String, Long> leadsByStatus = new LinkedHashMap<>();
        jdbc.sql("SELECT status, count(*) AS total FROM leads WHERE property_id = :propertyId GROUP BY status")
                .param("propertyId", propertyId)
                .query((rs, rowNum) -> Map.entry(rs.getString("status"), rs.getLong("total")))
                .list()
                .forEach(entry -> leadsByStatus.put(entry.getKey(), entry.getValue()));

        long leads = leadsByStatus.values().stream().mapToLong(Long::longValue).sum();

        List<PlacementSummary> placements = placementService.activeFor(propertyId).stream()
                .map(placement -> new PlacementSummary(
                        placement.getSurface().name(),
                        placement.getScopeKey(),
                        placement.getSlotIndex(),
                        placement.getStartsOn(),
                        placement.getEndsOn()))
                .toList();

        return new ListingAnalytics(
                propertyId,
                property.getTitle(),
                property.getStatus(),
                property.getViewCount(),
                viewsInPeriod,
                leads,
                leadsByStatus,
                conversion(viewsInPeriod, leads),
                fillGaps(viewSeries(ownerId, propertyId, from, today), from, today),
                placements,
                marketComparison.compare(property));
    }

    // -- queries -------------------------------------------------------------

    private long viewsBetween(UUID ownerId, LocalDate from, LocalDate to) {
        return scalar("""
                SELECT coalesce(sum(d.views), 0)
                FROM property_view_daily d
                JOIN properties p ON p.id = d.property_id
                WHERE p.owner_id = :ownerId AND d.day BETWEEN :from AND :to
                """, Map.of("ownerId", ownerId, "from", from, "to", to));
    }

    private long leadsBetween(UUID ownerId, LocalDate from, LocalDate to) {
        return scalar("""
                SELECT count(*)
                FROM leads l
                JOIN properties p ON p.id = l.property_id
                WHERE p.owner_id = :ownerId
                  AND l.created_at >= CAST(:from AS date)
                  AND l.created_at < CAST(:to AS date) + 1
                """, Map.of("ownerId", ownerId, "from", from, "to", to));
    }

    private List<DailyPoint> viewSeries(UUID ownerId, UUID propertyId, LocalDate from, LocalDate to) {
        String sql = """
                SELECT d.day, sum(d.views) AS views
                FROM property_view_daily d
                JOIN properties p ON p.id = d.property_id
                WHERE p.owner_id = :ownerId
                  AND d.day BETWEEN :from AND :to
                """ + (propertyId == null ? "" : " AND d.property_id = :propertyId ") + """
                GROUP BY d.day ORDER BY d.day
                """;

        var spec = jdbc.sql(sql)
                .param("ownerId", ownerId)
                .param("from", from)
                .param("to", to);
        if (propertyId != null) {
            spec = spec.param("propertyId", propertyId);
        }
        return spec.query((rs, rowNum) ->
                new DailyPoint(rs.getObject("day", LocalDate.class), rs.getLong("views"))).list();
    }

    private List<ListingPerformance> listingPerformance(UUID ownerId, LocalDate from, LocalDate to,
            String order, int limit) {
        /*
         * Views and leads are counted in separate subqueries rather than joined
         * directly. Joining both to properties multiplies them together — the
         * same Cartesian trap that inflated the detail payload earlier — and the
         * numbers would be silently, plausibly wrong.
         */
        String sql = """
                SELECT p.id, p.title, p.status, p.city, p.price, p.verified,
                       coalesce(v.views, 0)  AS views,
                       coalesce(l.leads, 0)  AS leads,
                       EXISTS (SELECT 1 FROM placements pl
                               WHERE pl.property_id = p.id AND pl.status = 'ACTIVE'
                                 AND pl.period @> CURRENT_DATE) AS promoted
                FROM properties p
                LEFT JOIN (
                    SELECT property_id, sum(views) AS views FROM property_view_daily
                    WHERE day BETWEEN :from AND :to GROUP BY property_id
                ) v ON v.property_id = p.id
                LEFT JOIN (
                    SELECT property_id, count(*) AS leads FROM leads
                    WHERE created_at >= CAST(:from AS date) AND created_at < CAST(:to AS date) + 1
                    GROUP BY property_id
                ) l ON l.property_id = p.id
                WHERE p.owner_id = :ownerId AND p.status = 'ACTIVE'
                ORDER BY %s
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
                            rs.getObject("id", UUID.class),
                            rs.getString("title"),
                            PropertyStatus.valueOf(rs.getString("status")),
                            rs.getString("city"),
                            rs.getBigDecimal("price"),
                            views,
                            leads,
                            conversion(views, leads),
                            rs.getBoolean("promoted"),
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

    // -- shaping -------------------------------------------------------------

    /**
     * Inserts zeroes for days with no views.
     *
     * <p>Without this a chart silently draws a straight line between two
     * distant points, which reads as steady traffic on days that had none.
     */
    private static List<DailyPoint> fillGaps(List<DailyPoint> points, LocalDate from, LocalDate to) {
        Map<LocalDate, Long> byDay = new HashMap<>();
        points.forEach(point -> byDay.put(point.day(), point.views()));

        List<DailyPoint> filled = new ArrayList<>();
        for (LocalDate day = from; !day.isAfter(to); day = day.plusDays(1)) {
            filled.add(new DailyPoint(day, byDay.getOrDefault(day, 0L)));
        }
        return filled;
    }

    /** Leads per hundred views. Null rather than zero when nobody has looked yet. */
    private static Double conversion(long views, long leads) {
        if (views <= 0) {
            return null;
        }
        return BigDecimal.valueOf(leads * 100.0 / views)
                .setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    /** Null when there is no baseline — "up 100%" from zero is not information. */
    private static Double percentChange(long before, long now) {
        if (before <= 0) {
            return null;
        }
        return BigDecimal.valueOf((now - before) * 100.0 / before)
                .setScale(1, RoundingMode.HALF_UP).doubleValue();
    }
}
