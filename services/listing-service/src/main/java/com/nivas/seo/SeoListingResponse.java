package com.nivas.seo;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.nivas.contracts.listing.AddressVisibility;
import com.nivas.contracts.listing.Amenity;
import com.nivas.contracts.listing.ContactPreference;
import com.nivas.contracts.listing.Facing;
import com.nivas.contracts.listing.Furnishing;
import com.nivas.contracts.listing.ListingType;
import com.nivas.contracts.listing.PossessionStatus;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.contracts.listing.PropertyType;
import com.nivas.contracts.listing.TenantPreference;
import com.nivas.seller.SellerSummary;

/**
 * The public SEO detail (§3.2): exactly what a listing page and its JSON-LD may
 * show. Built from listing fields and the seller replica only; no owner id,
 * phone, email or view count can reach it because none is a field here.
 */
public record SeoListingResponse(
        UUID id,
        String ref,
        String slug,
        PropertyStatus status,
        ListingType listingType,
        PropertyType propertyType,
        String title,
        String description,
        BigDecimal price,
        BigDecimal pricePerSqft,
        BigDecimal maintenanceMonthly,
        BigDecimal securityDeposit,
        boolean priceNegotiable,
        LocalDate availableFrom,
        Short bedrooms,
        Short bathrooms,
        Short balconies,
        Furnishing furnishing,
        Integer carpetAreaSqft,
        Integer builtUpAreaSqft,
        Short floorNumber,
        Short totalFloors,
        Short ageYears,
        Facing facing,
        PossessionStatus possessionStatus,
        TenantPreference tenantPreference,
        String reraId,
        City city,
        Locality locality,
        AddressVisibility addressVisibility,
        String addressLine,
        String pincode,
        Double latitude,
        Double longitude,
        List<Amenity> amenities,
        List<Image> images,
        SellerSummary seller,
        ContactPreference contactPreference,
        Instant publishedAt,
        Instant updatedAt,
        Instant expiresAt) {

    public record City(String slug, String name, String state) {
    }

    public record Locality(String slug, String urlSlug, String name) {
    }

    /** {@code og} is present only for uploaded media (BE1-14); it is left out, not null, otherwise. */
    public record Image(String url, String caption, Integer width, Integer height, int position,
            @JsonInclude(JsonInclude.Include.NON_NULL) String og) {
    }

    /** The 410 body: what the web needs to render a "gone" page with links to similar homes (GoneInfo). */
    public record Gone(String code, String ref, String slug, PropertyStatus status, Instant closedAt,
            String citySlug, String localityUrlSlug, ListingType listingType, PropertyType propertyType,
            Short bedrooms) {
    }

    /** {@code GET /seo/listings/resolve}: LIVE or GONE, with {@code status}/{@code closedAt} only when GONE. */
    public record Resolved(String state, UUID id, String ref, String slug, String citySlug, String localityUrlSlug,
            ListingType listingType, PropertyType propertyType, Short bedrooms,
            @JsonInclude(JsonInclude.Include.NON_NULL) PropertyStatus status,
            @JsonInclude(JsonInclude.Include.NON_NULL) Instant closedAt) {
    }
}
