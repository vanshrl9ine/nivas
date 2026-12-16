package com.nivas.analytics.dto;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.nivas.analytics.market.ComparableScope;
import com.nivas.analytics.market.PriceBand;
import com.nivas.contracts.listing.PropertyStatus;

public final class AnalyticsDtos {

    private AnalyticsDtos() {
    }

    /** One day in a series. Gaps are filled with zero, so charts do not lie. */
    public record DailyPoint(LocalDate day, long views, long leads) {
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
            /**
             * Leads per hundred views. The number that actually measures a listing.
             * Null with no views, or when leads outnumber recorded views.
             */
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
            boolean verified) {
    }

    /**
     * A single listing's detail page in the dashboard.
     *
     * <p>{@code marketComparison} and {@code pricePosition} are the parts a
     * seller cannot get anywhere else: their price against comparable live
     * listings, in total and per square foot.
     *
     * <p>The monolith also carried the listing's active placements here. They
     * belong to monetization-service now, and analytics answers from its own
     * tables only, so the client asks monetization for that panel directly.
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
            MarketComparison marketComparison,
            PricePosition pricePosition) {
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

    /**
     * Views to enquiries to responses, over one window.
     *
     * @param conversionPercent   leads per hundred views; null when nobody looked
     * @param responseRatePercent share of those leads the seller has answered
     */
    public record FunnelWindow(
            int days,
            long views,
            long leads,
            long respondedLeads,
            Double conversionPercent,
            Double responseRatePercent) {
    }

    /** One listing's funnel over the last 7 and 30 days, side by side. */
    public record ListingFunnel(
            UUID listingId,
            String title,
            PropertyStatus status,
            List<FunnelWindow> windows) {
    }

    /**
     * How quickly a seller answers enquiries.
     *
     * <p>Median and 90th percentile rather than a mean: one lead answered a
     * fortnight late would otherwise dominate the figure and hide that every
     * other enquiry was answered within the hour.
     *
     * @param awaitingResponse leads in the window not yet answered at all
     */
    public record ResponseTimeStats(
            int days,
            long leads,
            long responded,
            long awaitingResponse,
            Double responseRatePercent,
            Double medianMinutes,
            Double p90Minutes,
            Double within1HourPercent,
            Double within24HoursPercent) {
    }

    /**
     * Price per square foot against comparable live listings.
     *
     * @param percentile                 0-100: share of comparables cheaper per sqft
     * @param differenceFromMedianPercent positive means dearer than the median
     */
    public record PricePosition(
            UUID listingId,
            BigDecimal pricePerSqft,
            ComparableScope scope,
            long comparableListings,
            BigDecimal p25PricePerSqft,
            BigDecimal medianPricePerSqft,
            BigDecimal p75PricePerSqft,
            Double percentile,
            PriceBand band,
            Double differenceFromMedianPercent,
            String verdict) {
    }

    /**
     * A suggested asking-price range for a listing being drafted: the middle
     * half of comparable listings' price per sqft, times the area.
     *
     * <p>The range rather than a single number on purpose. A point estimate from
     * a handful of comparables would look more precise than it is.
     */
    public record PriceEstimate(
            ComparableScope scope,
            long comparableListings,
            int areaSqft,
            BigDecimal low,
            BigDecimal suggested,
            BigDecimal high,
            BigDecimal p25PricePerSqft,
            BigDecimal medianPricePerSqft,
            BigDecimal p75PricePerSqft) {
    }
}
