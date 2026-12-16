package com.nivas.analytics;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import com.nivas.contracts.listing.PropertyStatus;

/** One row of {@code listing_facts}: what analytics knows about a listing. */
public record ListingFact(
        UUID id,
        UUID ownerId,
        PropertyStatus status,
        String title,
        String listingType,
        String propertyType,
        Short bedrooms,
        String city,
        UUID localityId,
        Integer areaSqft,
        BigDecimal price,
        BigDecimal pricePerSqft,
        boolean verified,
        long viewCount,
        Instant publishedAt,
        long version) {

    public boolean isOwnedBy(UUID userId) {
        return ownerId.equals(userId);
    }
}
