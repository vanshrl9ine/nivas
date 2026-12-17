package com.nivas.catalog.dto;

import com.nivas.contracts.listing.*;
import java.io.Serializable;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.nivas.contracts.listing.Amenity;
import com.nivas.contracts.listing.Facing;
import com.nivas.contracts.listing.Furnishing;
import com.nivas.contracts.listing.ListingType;
import com.nivas.catalog.domain.Locality;
import com.nivas.catalog.domain.Property;
import com.nivas.catalog.domain.PropertyImage;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.contracts.listing.PossessionStatus;
import com.nivas.contracts.listing.PropertyType;
import com.nivas.contracts.listing.TenantPreference;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public final class PropertyDtos {

    private PropertyDtos() {
    }

    /**
     * One photo: either an uploaded one by {@code mediaId} (BE1-14) or a pasted
     * link by {@code url}.
     */
    public record ImagePayload(
            /**
             * http(s) only: the URL is rendered as an image source and a link, so
             * {@code javascript:} or {@code data:} would be stored script.
             */
            @Size(max = 2000)
            @Pattern(regexp = "(?i)https?://\\S+", message = "must be an http or https link") String url,
            @Size(max = 180) String caption,
            @Min(1) Integer width,
            @Min(1) Integer height,
            java.util.UUID mediaId) {

        /** A link only, as before uploads. */
        public ImagePayload(String url, String caption, Integer width, Integer height) {
            this(url, caption, width, height, null);
        }
    }

    public record UpsertPropertyRequest(
            @NotBlank @Size(min = 10, max = 180) String title,
            @Size(max = 8000) String description,

            @NotNull ListingType listingType,
            @NotNull PropertyType propertyType,

            // Digits match the columns (numeric(14,2) and (12,2)): a larger value
            // used to reach Postgres and come back as a 409 "conflict".
            @NotNull @DecimalMin(value = "1.0") @Digits(integer = 12, fraction = 2) BigDecimal price,
            @DecimalMin("0.0") @Digits(integer = 10, fraction = 2) BigDecimal maintenanceMonthly,
            @DecimalMin("0.0") @Digits(integer = 12, fraction = 2) BigDecimal securityDeposit,
            boolean priceNegotiable,
            LocalDate availableFrom,

            @Min(0) @Max(50) Short bedrooms,
            @Min(0) @Max(50) Short bathrooms,
            @Min(0) @Max(50) Short balconies,
            Furnishing furnishing,
            @Min(1) Integer carpetAreaSqft,
            @Min(1) Integer builtUpAreaSqft,
            /** Negative for basements; 0 is the ground floor. */
            @Min(-3) @Max(200) Short floorNumber,
            @Min(1) @Max(200) Short totalFloors,
            @Min(0) @Max(200) Short ageYears,

            UUID localityId,
            @Size(max = 255) String addressLine,
            @NotBlank @Size(max = 80) String city,
            @NotBlank @Size(max = 80) String state,
            @Pattern(regexp = "[0-9]{6}", message = "must be a 6-digit PIN code") String pincode,
            @Min(-90) @Max(90) Double latitude,
            @Min(-180) @Max(180) Double longitude,

            /**
             * A RERA registration number, checked against {@link com.nivas.catalog.ReraIds} (DEC-82).
             * Required for an under-construction sale in a state listed in
             * {@code NIVAS_RERA_REQUIRED_STATES} ({@code project_rera_required}).
             */
            @Size(max = 64) String reraId,
            /**
             * Whether the street address is shown publicly (F-27). Left out on
             * create: PRIVATE for an owner, PUBLIC for an agent; left out on
             * update: unchanged.
             */
            AddressVisibility addressVisibility,
            /**
             * F-46: ENQUIRY_ONLY sellers never have their number revealed. Left
             * out on create: PHONE_AND_ENQUIRY; on update: unchanged.
             */
            ContactPreference contactPreference,
            /**
             * F-46: no competitors' promoted homes on this listing's page. Left
             * out on create: false; on update: unchanged.
             */
            Boolean conquestOptOut,
            /**
             * Warnings the seller has seen and confirmed (F-26): {@code PRICE_OUTLIER}
             * publishes an outlier price and flags it for review.
             */
            @Size(max = 5) List<@Size(max = 32) String> confirmWarnings,

            /** Defaults to READY_TO_MOVE when a seller does not say. */
            PossessionStatus possessionStatus,
            /** Rentals only — ignored on a sale listing. */
            TenantPreference tenantPreference,
            Facing facing,

            Set<Amenity> amenities,
            // More than 20 is refused with too_many_images; this only bounds the request.
            @Valid @Size(max = 100) List<ImagePayload> images,

            /**
             * BE1-20 (F-36): {@code {gaClientId}}, sent by the browser only with
             * analytics consent. Read on create only; an id not of GA's shape is
             * ignored.
             */
            ListingAnalytics analytics) {
    }

    /** {@code analytics} on a listing create: GA's client id, nothing else. */
    public record ListingAnalytics(@Size(max = 64) String gaClientId) {
    }

    /**
     * @param reason optional, for closing transitions: why the owner took it
     *               down (e.g. SOLD_ON_NIVAS, SOLD_ELSEWHERE, NO_LONGER_AVAILABLE).
     *               Free-form but short; kept so the seller's history and the
     *               analytics service can tell a sale from a withdrawal.
     */
    public record StatusChangeRequest(@NotNull PropertyStatus status,
            @jakarta.validation.constraints.Size(max = 32) String reason) {
    }

    public record ImageResponse(UUID id, String url, String caption, int position, Integer width, Integer height) {

        static ImageResponse from(PropertyImage image) {
            return new ImageResponse(image.getId(), image.getUrl(), image.getCaption(),
                    image.getPosition(), image.getWidth(), image.getHeight());
        }
    }

    /**
     * Includes the centroid so a client can centre a map, or prefill a new
     * listing's coordinates from the locality the owner picked — without which
     * every listing would need the owner to know its latitude.
     */
    public record LocalityResponse(
            UUID id,
            String slug,
            String name,
            String city,
            String state,
            Double latitude,
            Double longitude,
            String urlSlug) {

        public static LocalityResponse from(Locality locality) {
            return new LocalityResponse(locality.getId(), locality.getSlug(), locality.getName(),
                    locality.getCity(), locality.getState(),
                    locality.getLatitude(), locality.getLongitude(), locality.getUrlSlug());
        }

        public static LocalityResponse from(com.nivas.place.PlaceDirectory.Locality locality) {
            return new LocalityResponse(locality.id(), locality.slug(), locality.name(), locality.cityName(),
                    locality.state(), locality.latitude(), locality.longitude(), locality.urlSlug());
        }
    }

    public record OwnerResponse(UUID id, String fullName, String phone) {
    }

    /**
     * The full listing payload.
     *
     * <p>{@link Serializable} because instances are cached in Redis; the JSON
     * serialiser does not require it, but keeping the marker makes the intent
     * explicit and guards against someone swapping the serialiser later.
     */
    public record PropertyDetailResponse(
            UUID id,
            String title,
            String description,
            ListingType listingType,
            PropertyType propertyType,
            PropertyStatus status,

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

            LocalityResponse locality,
            String addressLine,
            String city,
            String state,
            String pincode,
            Double latitude,
            Double longitude,

            String reraId,
            PossessionStatus possessionStatus,
            TenantPreference tenantPreference,
            Facing facing,
            boolean verified,
            /** The owner's views only; left out of the public payload. */
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            Long viewCount,
            Set<Amenity> amenities,
            List<ImageResponse> images,
            /** The owner's views only: the public payload has {@link #seller} instead. */
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            OwnerResponse owner,

            Instant publishedAt,
            Instant expiresAt,
            Instant createdAt,
            Instant updatedAt,

            /** Permanent public reference; null only for a listing created before refs, until the backfill. */
            String ref,
            /** Computed from structured fields (§3.2); the web URL is {@code /properties/{slug}-{ref}}. */
            String slug,
            String citySlug,
            String localityUrlSlug,
            com.nivas.seller.SellerSummary seller,
            /** PRIVATE: no address line and coordinates to 2 decimals on public payloads (F-27). */
            AddressVisibility addressVisibility,
            ContactPreference contactPreference,
            boolean conquestOptOut) implements Serializable {

        /**
         * @param seller the local replica of the owner's profile; null when the
         *               user event has not arrived yet, in which case the owner
         *               block carries the id alone rather than failing the read
         */
        public static PropertyDetailResponse from(Property property, com.nivas.seller.SellerProfile seller,
                com.nivas.catalog.ListingSlugs.Identity identity) {
            return from(property, seller, identity, false);
        }

        /**
         * @param forPublic true for {@code GET /properties/{id}}: no owner block
         *                  and no view count, and the address projection of
         *                  {@link com.nivas.catalog.PublicLocation}; false for
         *                  the owner's and admins' views
         */
        public static PropertyDetailResponse from(Property property, com.nivas.seller.SellerProfile seller,
                com.nivas.catalog.ListingSlugs.Identity identity, boolean forPublic) {
            var locality = property.getLocality() == null
                    ? null
                    : LocalityResponse.from(property.getLocality());

            // Contact details are intentionally part of the public payload for a
            // listing: reaching the owner is the point of the product. Email is
            // not exposed — enquiries go through the lead endpoint so they can be
            // rate limited and attributed.
            var owner = forPublic ? null : new OwnerResponse(
                    property.getOwnerId(),
                    seller == null ? null : seller.getFullName(),
                    seller == null ? null : seller.getPhone());
            var location = com.nivas.catalog.PublicLocation.of(property);

            return new PropertyDetailResponse(
                    property.getId(),
                    property.getTitle(),
                    property.getDescription(),
                    property.getListingType(),
                    property.getPropertyType(),
                    property.getStatus(),
                    property.getPrice(),
                    property.pricePerSqft(),
                    property.getMaintenanceMonthly(),
                    property.getSecurityDeposit(),
                    property.isPriceNegotiable(),
                    property.getAvailableFrom(),
                    property.getBedrooms(),
                    property.getBathrooms(),
                    property.getBalconies(),
                    property.getFurnishing(),
                    property.getCarpetAreaSqft(),
                    property.getBuiltUpAreaSqft(),
                    property.getFloorNumber(),
                    property.getTotalFloors(),
                    property.getAgeYears(),
                    locality,
                    forPublic ? location.addressLine() : property.getAddressLine(),
                    property.getCity(),
                    property.getState(),
                    property.getPincode(),
                    forPublic ? location.latitude() : property.getLatitude(),
                    forPublic ? location.longitude() : property.getLongitude(),
                    property.getReraId(),
                    property.getPossessionStatus(),
                    property.getTenantPreference(),
                    property.getFacing(),
                    property.isVerified(),
                    forPublic ? null : property.getViewCount(),
                    Set.copyOf(property.getAmenities()),
                    property.getImages().stream().map(ImageResponse::from).toList(),
                    owner,
                    property.getPublishedAt(),
                    property.getExpiresAt(),
                    property.getCreatedAt(),
                    property.getUpdatedAt(),
                    identity.ref(),
                    identity.slug(),
                    identity.citySlug(),
                    identity.localityUrlSlug(),
                    com.nivas.seller.SellerSummary.of(seller),
                    location.addressVisibility(),
                    property.getContactPreference(),
                    property.isConquestOptOut());
        }
    }

    /** Compact shape for an owner's own listing list. */
    public record OwnerListingResponse(
            UUID id,
            String title,
            PropertyStatus status,
            ListingType listingType,
            PropertyType propertyType,
            BigDecimal price,
            String city,
            long viewCount,
            int imageCount,
            Instant publishedAt,
            Instant expiresAt,
            String closedReason,
            Instant updatedAt,
            Instant refreshedAt,
            String ref,
            String slug,
            String citySlug,
            String localityUrlSlug) {

        public static OwnerListingResponse from(Property property, com.nivas.catalog.ListingSlugs.Identity identity) {
            return new OwnerListingResponse(
                    property.getId(),
                    property.getTitle(),
                    property.getStatus(),
                    property.getListingType(),
                    property.getPropertyType(),
                    property.getPrice(),
                    property.getCity(),
                    property.getViewCount(),
                    property.getImages().size(),
                    property.getPublishedAt(),
                    property.getExpiresAt(),
                    property.getClosedReason(),
                    property.getUpdatedAt(),
                    property.getRefreshedAt(),
                    identity.ref(),
                    identity.slug(),
                    identity.citySlug(),
                    identity.localityUrlSlug());
        }
    }
}
