package com.nivas.stats;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.contracts.listing.ListingType;
import com.nivas.stats.StatsDtos.PriceStats;
import com.nivas.web.SearchApiException;

import io.swagger.v3.oas.annotations.Hidden;

/**
 * Asking-price reference for listing-service's publish-time outlier check
 * (F-26, BE1-18). Service token only: {@code /internal/**} needs the internal
 * authority, so a user token is 403. The caller skips the check on any error,
 * so this never blocks a publish.
 */
@Hidden
@RestController
@RequestMapping("/internal/search")
public class InternalPriceStatsController {

    private final PlaceStatsService stats;

    public InternalPriceStatsController(PlaceStatsService stats) {
        this.stats = stats;
    }

    @GetMapping("/price-stats")
    public PriceStats priceStats(@RequestParam(required = false) String citySlug,
            @RequestParam(required = false) String localitySlug,
            @RequestParam(required = false) ListingType listingType,
            @RequestParam(required = false) String propertyType,
            @RequestParam(required = false) Short bedrooms) {
        if (citySlug == null || citySlug.isBlank()) {
            throw SearchApiException.invalidParameter("citySlug", "citySlug is required");
        }
        if (listingType == null) {
            throw SearchApiException.invalidParameter("listingType", "listingType is required");
        }
        if (bedrooms != null && bedrooms < 0) {
            throw SearchApiException.invalidParameter("bedrooms", "bedrooms cannot be negative");
        }
        return stats.priceStats(citySlug.trim().toLowerCase(java.util.Locale.ROOT),
                localitySlug == null || localitySlug.isBlank() ? null : localitySlug.trim(), listingType,
                propertyType, bedrooms);
    }
}
