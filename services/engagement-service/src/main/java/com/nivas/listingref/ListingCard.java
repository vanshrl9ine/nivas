package com.nivas.listingref;

import java.math.BigDecimal;
import java.time.Instant;

import com.nivas.searchclient.SearchDtos.PropertySummary;

/**
 * A listing as a card: the search result shape, plus whether it can still be had.
 *
 * <p>Field names match search-service's {@code PropertySummary} so clients that
 * rendered the monolith's shortlist keep working; {@code status} and
 * {@code available} are the additions, and {@code ref} and {@code slug} for links
 * (BE3-18). Nothing about the seller: no owner id, phone or email (F-38).
 *
 * <p>The monolith silently dropped a saved listing that had gone off the market.
 * Here it stays, greyed out: a buyer who saved a flat and comes back to find it
 * missing assumes the app lost it, while "rented out" is an answer.
 *
 * @param status    ACTIVE, SOLD, RENTED, EXPIRED, ...; null when this service has
 *                  never seen the listing (a replica that has not caught up)
 * @param available whether a buyer can still enquire about it
 */
public record ListingCard(
        String id,
        String status,
        boolean available,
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
        String possessionStatus,
        BigDecimal priceDropPercent,
        Integer imageCount,
        String coverImageUrl,
        Long viewCount,
        Instant publishedAt,
        // BE3-18: what a link needs (/properties/{slug}-{ref}); null when not known yet.
        String ref,
        String slug) {

    /**
     * DEC-05: no listing is "Verified" (the paid badge was withdrawn and reset),
     * so a card never claims it, whatever a replica or search still holds. The
     * field stays, always false, because the summary contract keeps it.
     */
    static final Boolean NOT_VERIFIED = Boolean.FALSE;

    static ListingCard of(ListingRef ref) {
        return new ListingCard(
                ref.getId().toString(),
                ref.getStatus() == null ? null : ref.getStatus().name(),
                ref.isActive(),
                ref.getTitle(),
                ref.getListingType(),
                ref.getPropertyType(),
                ref.getPrice(),
                ref.getPricePerSqft(),
                ref.getBedrooms(),
                ref.getBathrooms(),
                ref.getAreaSqft(),
                ref.getFurnishing(),
                ref.getLocalityName(),
                ref.getCity(),
                ref.getLatitude(),
                ref.getLongitude(),
                NOT_VERIFIED,
                ref.getPossessionStatus(),
                ref.getPriceDropPercent(),
                ref.getImageCount(),
                ref.getCoverImageUrl(),
                ref.getViewCount(),
                ref.getPublishedAt(),
                ref.getRef(),
                ref.getSlug());
    }

    /**
     * A search result as a card. Search only returns live listings, so it is
     * available by definition.
     */
    public static ListingCard fromSearch(PropertySummary s) {
        return new ListingCard(s.id(), "ACTIVE", true, s.title(), s.listingType(), s.propertyType(), s.price(),
                s.pricePerSqft(), s.bedrooms(), s.bathrooms(), s.areaSqft(), s.furnishing(), s.localityName(),
                s.city(), s.latitude(), s.longitude(), NOT_VERIFIED, s.possessionStatus(), s.priceDropPercent(),
                s.imageCount(), s.coverImageUrl(), s.viewCount(), s.publishedAt(), null, null);
    }

    /** A listing this service has no snapshot of: an id and an honest "not available". */
    static ListingCard unknown(String id) {
        return new ListingCard(id, null, false, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null);
    }
}
