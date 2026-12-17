package com.nivas.map;

import java.math.BigDecimal;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

/** {@code GET /api/v1/search/map} (§3.12, BE2-27). */
public final class MapDtos {

    private MapDtos() {
    }

    /** Either {@code clusters} or {@code pins}, never both. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MapResponse(long total, List<Cluster> clusters, List<Pin> pins) {
    }

    /** Listings near a point; the point is never finer than the coarsest listing in it allows. */
    public record Cluster(double lat, double lon, long count) {
    }

    /** One listing, at its public projection: 2 decimal places for a private address, 3 otherwise. */
    public record Pin(String id, String ref, String slug, Double lat, Double lon, BigDecimal price, Short bedrooms,
            String listingType) {
    }
}
