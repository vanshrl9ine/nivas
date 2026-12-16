package com.nivas.contracts.events;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import com.nivas.contracts.listing.Amenity;
import com.nivas.contracts.listing.Facing;
import com.nivas.contracts.listing.Furnishing;
import com.nivas.contracts.listing.ListingType;
import com.nivas.contracts.listing.PossessionStatus;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.contracts.listing.PropertyType;
import com.nivas.contracts.listing.TenantPreference;

/**
 * Everything another service may know about a listing, as of one committed
 * version.
 *
 * <p>This is event-carried state transfer: consumers build their own read models
 * from it and never call back to listing-service to fill gaps. It is also what
 * replaced the monolith indexer's direct read of the listings table.
 *
 * <p>{@code version} is the committed optimistic-lock version of the row. A
 * consumer that keeps the newest snapshot per id and ignores lower versions
 * converges on the truth regardless of delivery order — that is the whole
 * correctness argument, so producers must only ever build this after flushing.
 *
 * <p>Derived values ({@code pricePerSqft}, {@code priceDropPercent},
 * {@code coverImageUrl}, {@code qualityScore}) are computed by the producer,
 * which owns the data they come from (price history, images). A consumer must
 * not try to recompute them.
 */
public record ListingSnapshot(
        UUID id,
        long version,
        UUID ownerId,
        PropertyStatus status,

        String title,
        String description,
        ListingType listingType,
        PropertyType propertyType,
        PossessionStatus possessionStatus,
        TenantPreference tenantPreference,
        Facing facing,
        Furnishing furnishing,
        List<Amenity> amenities,

        Short bedrooms,
        Short bathrooms,
        Short balconies,
        Short floorNumber,
        Short totalFloors,
        Short ageYears,
        Integer carpetAreaSqft,
        Integer builtUpAreaSqft,

        BigDecimal price,
        BigDecimal pricePerSqft,
        BigDecimal priceDropPercent,
        BigDecimal maintenanceMonthly,
        BigDecimal securityDeposit,
        boolean priceNegotiable,

        UUID localityId,
        String localitySlug,
        String localityName,
        String city,
        String state,
        String pincode,
        String addressLine,
        Double latitude,
        Double longitude,

        String reraId,
        boolean verified,
        long viewCount,
        int imageCount,
        String coverImageUrl,
        int qualityScore,

        LocalDate availableFrom,
        Instant publishedAt,
        Instant expiresAt,
        Instant createdAt,
        Instant updatedAt) {

    /** Whether this snapshot describes something a buyer may find. */
    public boolean searchable() {
        return status != null && status.isSearchable();
    }
}
