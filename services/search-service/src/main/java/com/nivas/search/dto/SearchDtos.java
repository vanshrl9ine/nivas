package com.nivas.search.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import com.nivas.contracts.listing.Amenity;
import com.nivas.contracts.listing.Facing;
import com.nivas.contracts.listing.Furnishing;
import com.nivas.contracts.listing.ListingType;
import com.nivas.contracts.listing.PossessionStatus;
import com.nivas.contracts.listing.PropertyType;
import com.nivas.contracts.listing.TenantPreference;
import com.nivas.common.PageResponse;

import com.nivas.common.exception.BadRequestException;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

public final class SearchDtos {

    private SearchDtos() {
    }

    /**
     * Every filter the search endpoint understands.
     *
     * <p>Bound from query parameters, so it is a flat record rather than a nested
     * object graph — a URL is the thing users share, bookmark and paste into
     * support tickets, and it should stay legible.
     */
    public record SearchRequest(
            @Size(max = 200) String q,

            String city,
            List<String> localitySlugs,

            ListingType listingType,
            List<PropertyType> propertyTypes,

            @DecimalMin("0") BigDecimal minPrice,
            @DecimalMin("0") BigDecimal maxPrice,

            /** Matches any of the given counts; {@code 4} means "4 or more". */
            List<Short> bedrooms,

            @Min(0) Integer minAreaSqft,
            @Min(0) Integer maxAreaSqft,

            /** At least this many, not exactly. */
            @Min(0) @Max(10) Short minBathrooms,
            @Min(0) @Max(10) Short minBalconies,

            /** Nothing older than this, in years. */
            @Min(0) @Max(100) Short maxAgeYears,

            /** The comparison a buyer actually makes between two different sizes. */
            @DecimalMin("0") BigDecimal maxPricePerSqft,

            /** Rentals hide a lot of their true cost in maintenance. */
            @DecimalMin("0") BigDecimal maxMaintenanceMonthly,

            Boolean priceNegotiableOnly,

            /*
             * Floor preferences. Ground and top are the two common hard
             * objections — security and damp at the bottom, heat at the top — so
             * they get their own toggles rather than making a user reason in
             * numbers.
             */
            Boolean notGroundFloor,
            Boolean notTopFloor,
            @Min(0) Short minFloor,
            @Min(0) Short maxFloor,

            /** A listing with no photographs is barely a listing. */
            @Min(0) @Max(50) Integer minImageCount,

            /** Posted within this many days. */
            @Min(1) @Max(365) Integer newInLastDays,

            /** Must be available to move into by this date. */
            LocalDate availableBy,

            List<PossessionStatus> possessionStatuses,

            /**
             * Who the searcher is, not what the listing says.
             *
             * <p>A bachelor should see listings open to bachelors *and* those
             * open to anyone. See {@link TenantPreference#matchable()}.
             */
            TenantPreference tenantPreference,

            List<Facing> facings,

            Boolean reraApprovedOnly,

            /** Only listings that have come down in price recently. */
            Boolean priceReducedOnly,

            List<Furnishing> furnishing,

            /** ALL of these must be present, not any — a filter, not a preference. */
            List<Amenity> amenities,

            Boolean verifiedOnly,

            /**
             * Only listings published at or after this instant. Not exposed as a
             * user-facing filter — it is what lets a saved-search alert ask
             * "what is new since I last told this user about it?".
             */
            Instant publishedAfter,

            // Point-radius search. All three are required together.
            @Min(-90) @Max(90) Double lat,
            @Min(-180) @Max(180) Double lon,
            @DecimalMin("0.1") Double radiusKm,

            // Map viewport search, as sent by a "search this area" button.
            Double topLeftLat,
            Double topLeftLon,
            Double bottomRightLat,
            Double bottomRightLon,

            SortOption sort,

            @Min(0) Integer page,
            @Min(1) @Max(100) Integer size) {

        public boolean hasText() {
            return q != null && !q.isBlank();
        }

        public boolean hasGeoPoint() {
            return lat != null && lon != null && radiusKm != null;
        }

        public boolean hasBoundingBox() {
            return topLeftLat != null && topLeftLon != null && bottomRightLat != null && bottomRightLon != null;
        }

        /**
         * Rejects geo input Elasticsearch would refuse, which used to surface
         * as a 500 (API-12). The box may cross the antimeridian (top-left
         * longitude east of bottom-right), but its top must not be below its
         * bottom.
         */
        public void requireValidGeo() {
            if (!hasBoundingBox()) {
                return;
            }
            for (Double latitude : List.of(topLeftLat, bottomRightLat)) {
                if (latitude < -90 || latitude > 90) {
                    throw new BadRequestException("Bounding-box latitudes must be between -90 and 90");
                }
            }
            for (Double longitude : List.of(topLeftLon, bottomRightLon)) {
                if (longitude < -180 || longitude > 180) {
                    throw new BadRequestException("Bounding-box longitudes must be between -180 and 180");
                }
            }
            if (topLeftLat < bottomRightLat) {
                throw new BadRequestException(
                        "The bounding box is upside down: topLeftLat must not be below bottomRightLat");
            }
        }

        /**
         * A public request must send a geo constraint whole. Half of one used to
         * be ignored silently, returning results from everywhere.
         */
        public void requireCompleteGeo() {
            long point = java.util.stream.Stream.of(lat, lon, radiusKm).filter(java.util.Objects::nonNull).count();
            if (point != 0 && point != 3) {
                throw new BadRequestException("lat, lon and radiusKm must be sent together");
            }
            long box = java.util.stream.Stream.of(topLeftLat, topLeftLon, bottomRightLat, bottomRightLon)
                    .filter(java.util.Objects::nonNull).count();
            if (box != 0 && box != 4) {
                throw new BadRequestException(
                        "topLeftLat, topLeftLon, bottomRightLat and bottomRightLon must be sent together");
            }
        }

        public SortOption effectiveSort() {
            if (sort != null) {
                return sort;
            }
            // With no query text every document scores the same, so relevance
            // order would be arbitrary. Newest-first is the sane default there.
            return hasText() ? SortOption.RELEVANCE : SortOption.NEWEST;
        }

        public int pageOrDefault() {
            return page == null ? 0 : page;
        }

        public int sizeOrDefault(int fallback) {
            return size == null ? fallback : size;
        }

        /**
         * A copy with the alerting knobs overridden and every filter preserved.
         *
         * <p>The one place in the codebase allowed to rebuild this record
         * positionally. Callers used to do it themselves, which broke on every
         * new filter — and, far worse, would have compiled cleanly if two
         * adjacent components of the same type were ever transposed, silently
         * swapping (say) two of the boolean toggles. Keeping the single copy
         * here means it sits directly under the component list it mirrors.
         */
        public SearchRequest refine(Instant newPublishedAfter, SortOption newSort,
                int newPage, int newSize) {
            return new SearchRequest(
                    q, city, localitySlugs, listingType, propertyTypes,
                    minPrice, maxPrice, bedrooms, minAreaSqft, maxAreaSqft,
                    minBathrooms, minBalconies, maxAgeYears, maxPricePerSqft,
                    maxMaintenanceMonthly, priceNegotiableOnly,
                    notGroundFloor, notTopFloor, minFloor, maxFloor,
                    minImageCount, newInLastDays, availableBy,
                    possessionStatuses, tenantPreference, facings,
                    reraApprovedOnly, priceReducedOnly,
                    furnishing, amenities, verifiedOnly,
                    newPublishedAfter,
                    lat, lon, radiusKm,
                    topLeftLat, topLeftLon, bottomRightLat, bottomRightLon,
                    newSort, newPage, newSize);
        }
    }

    public enum SortOption {
        RELEVANCE,
        PRICE_ASC,
        PRICE_DESC,
        AREA_DESC,
        NEWEST,
        /** Only meaningful alongside a geo point; falls back to relevance otherwise. */
        DISTANCE
    }

    /** A listing as it appears in a result list — deliberately smaller than the detail view. */
    public record PropertySummary(
            String id,
            String title,
            String listingType,
            String propertyType,
            BigDecimal price,
            BigDecimal pricePerSqft,
            Short bedrooms,
            Short bathrooms,
            Integer areaSqft,
            String furnishing,
            String localityName,
            String city,
            Double latitude,
            Double longitude,
            Boolean verified,
            /** READY_TO_MOVE / UNDER_CONSTRUCTION / NEW_LAUNCH. */
            String possessionStatus,
            /**
             * How far below its 90-day peak this is priced. Zero when it has not
             * come down — carried on the summary so a result card can show the
             * badge without a second request per row.
             */
            BigDecimal priceDropPercent,
            Integer imageCount,
            String coverImageUrl,
            Long viewCount,
            Instant publishedAt,
            /** Kilometres from the requested point; null unless the search had one. */
            Double distanceKm,
            Double score) {
    }

    public record FacetBucket(String key, String label, long count) {
    }

    public record PriceStats(BigDecimal min, BigDecimal max, BigDecimal avg) {
    }

    public record SearchResponse(
            PageResponse<PropertySummary> results,
            /** Facet name to its buckets, e.g. {@code propertyType -> [APARTMENT (42), VILLA (7)]}. */
            Map<String, List<FacetBucket>> facets,
            PriceStats priceStats,
            long tookMillis) {
    }

    public record SuggestionResponse(List<Suggestion> suggestions) {

        public record Suggestion(String text, String propertyId, String city) {
        }
    }
}
