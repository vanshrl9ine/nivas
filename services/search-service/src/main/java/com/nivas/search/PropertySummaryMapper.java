package com.nivas.search;

import java.math.BigDecimal;
import java.math.RoundingMode;

import org.springframework.data.elasticsearch.core.SearchHit;

import com.nivas.search.document.PropertyDocument;
import com.nivas.search.dto.SearchDtos.PropertySummary;

/**
 * Turns an indexed document into the summary shape every result list uses.
 *
 * <p>Shared rather than duplicated because search, trending and similar-listings
 * all return the same card. A second copy would drift the moment a field is
 * added, and the symptom would be one surface quietly missing data.
 */
public final class PropertySummaryMapper {

    private PropertySummaryMapper() {
    }

    /** For results that carry no distance or relevance score of their own. */
    public static PropertySummary toSummary(PropertyDocument doc) {
        return toSummary(doc, null, null);
    }

    /**
     * For search hits.
     *
     * <p>{@code distanceKm} is read from the sort values rather than recomputed:
     * when sorting by distance Elasticsearch has already calculated it, in the
     * unit requested, and recomputing would be both slower and subtly different.
     */
    public static PropertySummary fromHit(SearchHit<PropertyDocument> hit, boolean sortedByDistance) {
        Double distanceKm = null;

        if (sortedByDistance && !hit.getSortValues().isEmpty()
                && hit.getSortValues().get(0) instanceof Number distance) {
            double value = distance.doubleValue();
            // Documents with no location sort last with a sentinel of +Infinity.
            distanceKm = Double.isFinite(value)
                    ? BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP).doubleValue()
                    : null;
        }

        Double score = Float.isNaN(hit.getScore()) ? null : (double) hit.getScore();
        return toSummary(hit.getContent(), distanceKm, score);
    }

    private static PropertySummary toSummary(PropertyDocument doc, Double distanceKm, Double score) {
        // Carpet area is what buyers compare; built-up is the fallback.
        Integer area = doc.getCarpetAreaSqft() != null ? doc.getCarpetAreaSqft() : doc.getBuiltUpAreaSqft();
        int coordinateScale = "PRIVATE".equals(doc.getAddressVisibility()) ? 2 : 3;

        return new PropertySummary(
                doc.getId(),
                doc.getRef(),
                doc.getSlug(),
                doc.getTitle(),
                doc.getCitySlug(),
                doc.getCity(),
                doc.getLocalitySlug(),
                doc.getLocalityUrlSlug(),
                doc.getLocalityName(),
                doc.getSellerType(),
                doc.getListingType(),
                doc.getPropertyType(),
                plain(doc.getPrice()),
                plain(doc.getPricePerSqft()),
                doc.getBedrooms(),
                doc.getBathrooms(),
                doc.getCarpetAreaSqft(),
                area,
                doc.getFurnishing(),
                doc.getLocation() == null ? null : round(doc.getLocation().getLat(), coordinateScale),
                doc.getLocation() == null ? null : round(doc.getLocation().getLon(), coordinateScale),
                doc.getVerified(),
                doc.getPossessionStatus(),
                plain(doc.getPriceDropPercent()),
                doc.getImageCount(),
                doc.getCoverImageUrl(),
                doc.getViewCount(),
                doc.getPublishedAt(),
                distanceKm,
                score);
    }

    /**
     * A money or ratio value as a plain JSON number: {@code 15400000}, never
     * {@code 1.54E+7} or {@code 15400000.00}. Values read back from the index
     * arrive with arbitrary scale, and Jackson writes a negative scale in
     * exponent form, which the web and the contract checks refuse.
     */
    public static BigDecimal plain(BigDecimal value) {
        if (value == null) {
            return null;
        }
        BigDecimal stripped = value.stripTrailingZeros();
        return stripped.scale() < 0 ? stripped.setScale(0) : stripped;
    }

    /**
     * Rounds a public coordinate. The producer already rounds a private address
     * to 2 places; a public one is shown to 3 (about 100 m), as on the detail
     * page, so a card never carries more precision than the page it links to.
     */
    static Double round(double value, int scale) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return null;
        }
        return BigDecimal.valueOf(value).setScale(scale, RoundingMode.HALF_UP).doubleValue();
    }
}
