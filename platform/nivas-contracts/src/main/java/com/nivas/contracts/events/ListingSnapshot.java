package com.nivas.contracts.events;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import com.nivas.contracts.listing.AddressVisibility;
import com.nivas.contracts.listing.Amenity;
import com.nivas.contracts.listing.ContactPreference;
import com.nivas.contracts.listing.Facing;
import com.nivas.contracts.listing.Furnishing;
import com.nivas.contracts.listing.ListingType;
import com.nivas.contracts.listing.PossessionStatus;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.contracts.listing.PropertyType;
import com.nivas.contracts.listing.SellerType;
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
 *
 * <p><b>Round-2 fields</b> (all nullable or defaulted, so snapshots from an older
 * producer still parse, and older consumers ignore them):
 * <ul>
 *   <li>{@code ref}: the listing's permanent 8-character public reference
 *       (Crockford base32, lower case);</li>
 *   <li>{@code slug}: the computed URL slug, built from structured fields only
 *       (see {@code Slugs.listingSlug} in nivas-commons); the web URL is
 *       {@code /properties/{slug}-{ref}};</li>
 *   <li>{@code citySlug}, {@code localityUrlSlug}: canonical place slugs; the
 *       locality one is the short, city-relative slug ({@code koramangala}),
 *       while {@code localitySlug} stays the global key
 *       ({@code bengaluru-koramangala});</li>
 *   <li>{@code sellerType}: OWNER or AGENT;</li>
 *   <li>{@code addressVisibility}: when PRIVATE this snapshot is the <em>public
 *       projection</em>: {@code addressLine} is null and latitude/longitude are
 *       rounded to 2 decimal places. The canonical constructor enforces this, so
 *       no producer can leak a private address by mistake. Null means the
 *       producer predates the field;</li>
 *   <li>{@code contactPreference}: defaults to PHONE_AND_ENQUIRY;</li>
 *   <li>{@code conquestOptOut}: the seller opted out of competitors' promoted
 *       homes on their listing page; defaults to false.</li>
 * </ul>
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
        Instant updatedAt,

        String ref,
        String slug,
        String citySlug,
        String localityUrlSlug,
        SellerType sellerType,
        AddressVisibility addressVisibility,
        ContactPreference contactPreference,
        boolean conquestOptOut) {

    /** Decimal places kept for the map position of a listing whose address is private (about 1 km). */
    public static final int PRIVATE_COORDINATE_SCALE = 2;

    public ListingSnapshot {
        if (contactPreference == null) {
            contactPreference = ContactPreference.PHONE_AND_ENQUIRY;
        }
        if (addressVisibility == AddressVisibility.PRIVATE) {
            addressLine = null;
            latitude = round(latitude, PRIVATE_COORDINATE_SCALE);
            longitude = round(longitude, PRIVATE_COORDINATE_SCALE);
        }
    }

    /**
     * The pre-round-2 shape, kept so producers and tests written before the new
     * fields compile unchanged. The new fields take their defaults: no ref, slug
     * or place slugs, unknown seller type and address visibility,
     * PHONE_AND_ENQUIRY, no conquest opt-out.
     *
     * @deprecated use the canonical constructor and fill the round-2 fields.
     */
    @Deprecated
    public ListingSnapshot(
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
        this(id, version, ownerId, status, title, description, listingType, propertyType, possessionStatus,
                tenantPreference, facing, furnishing, amenities, bedrooms, bathrooms, balconies, floorNumber,
                totalFloors, ageYears, carpetAreaSqft, builtUpAreaSqft, price, pricePerSqft, priceDropPercent,
                maintenanceMonthly, securityDeposit, priceNegotiable, localityId, localitySlug, localityName, city,
                state, pincode, addressLine, latitude, longitude, reraId, verified, viewCount, imageCount,
                coverImageUrl, qualityScore, availableFrom, publishedAt, expiresAt, createdAt, updatedAt,
                null, null, null, null, null, null, null, false);
    }

    /** Whether this snapshot describes something a buyer may find. */
    public boolean searchable() {
        return status != null && status.isSearchable();
    }

    private static Double round(Double value, int scale) {
        if (value == null || value.isNaN() || value.isInfinite()) {
            return value;
        }
        return BigDecimal.valueOf(value).setScale(scale, RoundingMode.HALF_UP).doubleValue();
    }
}
