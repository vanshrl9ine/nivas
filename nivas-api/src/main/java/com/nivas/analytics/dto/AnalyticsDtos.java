package com.nivas.analytics.dto;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.nivas.contracts.listing.PropertyStatus;

public final class AnalyticsDtos {

    private AnalyticsDtos() {
    }

    /** One day in a series. Gaps are filled with zero, so charts do not lie. */
    public record DailyPoint(LocalDate day, long views) {
    }

    /**
     * The seller's portfolio at a glance.
     *
     * <p>Deliberately includes the previous period as well as the current one.
     * "412 views" means nothing on its own; "412, up from 300" is the number a
     * seller can act on.
     */
    public record PortfolioOverview(
            int activeListings,
            int draftListings,
            long totalViews,
            long viewsInPeriod,
            long viewsInPreviousPeriod,
            Double viewsChangePercent,
            long leadsInPeriod,
            long leadsInPreviousPeriod,
            Double leadsChangePercent,
            /** Leads per hundred views. The number that actually measures a listing. */
            Double conversionPer100Views,
            List<DailyPoint> viewSeries,
            List<ListingPerformance> topListings,
            List<ListingPerformance> needsAttention) {
    }

    /** One listing's numbers, for a table row. */
    public record ListingPerformance(
            UUID propertyId,
            String title,
            PropertyStatus status,
            String city,
            BigDecimal price,
            long views,
            long leads,
            Double conversionPer100Views,
            boolean promoted,
            boolean verified) {
    }

    /**
     * A single listing's detail page in the dashboard.
     *
     * <p>{@code marketComparison} is the part a seller cannot get anywhere else:
     * their price against comparable live listings.
     */
    public record ListingAnalytics(
            UUID propertyId,
            String title,
            PropertyStatus status,
            long totalViews,
            long viewsInPeriod,
            long leads,
            Map<String, Long> leadsByStatus,
            Double conversionPer100Views,
            List<DailyPoint> viewSeries,
            List<PlacementSummary> activePlacements,
            MarketComparison marketComparison) {
    }

    public record PlacementSummary(
            String surface,
            /** City, locality slug, or empty for a national surface. */
            String scope,
            int slotIndex,
            LocalDate startsOn,
            LocalDate endsOn) {
    }

    /**
     * Where this listing sits among comparable ones.
     *
     * <p>Comparable means the same city, listing type and bedroom count — the
     * axes a buyer actually filters on. Percentiles rather than an average,
     * because property prices are heavily skewed and a mean is dragged around by
     * a handful of penthouses.
     */
    public record MarketComparison(
            long comparableListings,
            BigDecimal yourPrice,
            BigDecimal medianPrice,
            BigDecimal percentile25,
            BigDecimal percentile75,
            /** Roughly where the price sits, 0-100. Null when there is nothing to compare against. */
            Integer yourPercentile,
            /** A plain-language reading of the above. */
            String verdict) {
    }
}
