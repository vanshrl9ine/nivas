package com.nivas.stats;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * Shapes of the place statistics (backlog §3.12, F-20 and F-26).
 *
 * <p>Every number comes from live listings in the index. There is no review or
 * rating data here, by design: resident ratings are held (DEC-14, tech-design
 * §A2), so nothing review-derived may appear on a locality page.
 */
public final class StatsDtos {

    private StatsDtos() {
    }

    /** {@code GET /api/v1/search/stats}. */
    public record PlaceStats(LocalDate asOf, ByListingType live, List<BhkMedian> medianRentByBhk,
            SalePrice salePrice, List<TypeCount> typeMix, ByListingType ownerListings) {
    }

    public record ByListingType(long rent, long sale) {
    }

    /** One BHK row; {@code bedrooms} 4 means "4 or more", as on {@code /search}. */
    public record BhkMedian(int bedrooms, BigDecimal median, long count) {
    }

    /** The sale price range; null on the page when fewer than three homes are for sale. */
    public record SalePrice(BigDecimal min, BigDecimal max, long count) {
    }

    public record TypeCount(String propertyType, long count) {
    }

    /** One row of {@code GET /api/v1/search/nearby-localities}. */
    public record NearbyLocality(String slug, String urlSlug, String name, double distanceKm, long liveListings,
            BigDecimal medianRent2Bhk) {
    }

    /** {@code GET /internal/search/price-stats}: the F-26 outlier check's reference. */
    public record PriceStats(long count, BigDecimal median, BigDecimal p10, BigDecimal p90) {
    }
}
