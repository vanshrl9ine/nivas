package com.nivas.catalog.snapshot;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.util.List;

import org.springframework.stereotype.Component;

import com.nivas.catalog.ListingSlugs;
import com.nivas.catalog.PropertyPriceChangeRepository;
import com.nivas.catalog.domain.Locality;
import com.nivas.catalog.domain.Property;
import com.nivas.catalog.domain.PropertyImage;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.listing.SellerType;
import com.nivas.messaging.OutboxRecorder;
import com.nivas.place.PlaceDirectory;
import com.nivas.seller.SellerProfile;
import com.nivas.seller.SellerProfileRepository;

/**
 * Builds the {@link ListingSnapshot} other services see, and records it.
 *
 * <p>Callers must flush before {@link #publish}: the snapshot carries the row's
 * optimistic-lock version, and consumers keep the highest version they have
 * seen. A snapshot built before the flush would carry the <em>old</em> version
 * and be discarded as stale by every consumer — a silent lost update.
 */
@Component
public class ListingSnapshots {

    static final Duration PRICE_DROP_WINDOW = Duration.ofDays(90);

    private final PropertyPriceChangeRepository priceChanges;
    private final OutboxRecorder outbox;
    private final Clock clock;
    private final PlaceDirectory places;
    private final SellerProfileRepository sellers;

    public ListingSnapshots(PropertyPriceChangeRepository priceChanges, OutboxRecorder outbox, Clock clock,
            PlaceDirectory places, SellerProfileRepository sellers) {
        this.priceChanges = priceChanges;
        this.outbox = outbox;
        this.clock = clock;
        this.places = places;
        this.sellers = sellers;
    }

    /** Records the current state in the outbox, in the caller's transaction. */
    public void publish(Property property) {
        ListingSnapshot snapshot = of(property);
        outbox.record(Topics.LISTING, EventTypes.LISTING_CHANGED, property.getId().toString(),
                property.getVersion(), snapshot);
    }

    public ListingSnapshot of(Property p) {
        Locality locality = p.getLocality();
        PropertyImage cover = p.coverImage();
        ListingSlugs.Identity identity = ListingSlugs.identity(p, places);
        // OWNER until the seller's profile has been replicated: anyone who is
        // not an agent sells as an owner.
        java.util.Optional<SellerProfile> seller = sellers.findById(p.getOwnerId());
        SellerType sellerType = seller.map(SellerProfile::getSellerType).orElse(SellerType.OWNER);
        boolean phoneVerified = seller.map(SellerProfile::isPhoneVerified).orElse(false);
        return new ListingSnapshot(
                p.getId(), p.getVersion(), p.getOwnerId(), p.getStatus(),
                p.getTitle(), p.getDescription(), p.getListingType(), p.getPropertyType(),
                p.getPossessionStatus(), p.getTenantPreference(), p.getFacing(), p.getFurnishing(),
                List.copyOf(p.getAmenities()),
                p.getBedrooms(), p.getBathrooms(), p.getBalconies(), p.getFloorNumber(), p.getTotalFloors(),
                p.getAgeYears(), p.getCarpetAreaSqft(), p.getBuiltUpAreaSqft(),
                p.getPrice(), p.pricePerSqft(), priceDropPercent(p), p.getMaintenanceMonthly(),
                p.getSecurityDeposit(), p.isPriceNegotiable(),
                locality == null ? null : locality.getId(),
                locality == null ? null : locality.getSlug(),
                locality == null ? null : locality.getName(),
                p.getCity(), p.getState(), p.getPincode(), p.getAddressLine(), p.getLatitude(), p.getLongitude(),
                p.getReraId(), p.isVerified(), p.getViewCount(), p.getImages().size(),
                cover == null ? null : cover.getUrl(),
                ListingQuality.assess(p, phoneVerified).score(),
                p.getAvailableFrom(), p.getPublishedAt(), p.getExpiresAt(), p.getCreatedAt(), p.getUpdatedAt(),
                identity.ref(), identity.slug(), identity.citySlug(), identity.localityUrlSlug(), sellerType,
                // With PRIVATE the snapshot constructor drops the address line and
                // rounds the coordinates: search and every consumer get the public projection.
                p.getAddressVisibility(), p.getContactPreference(), p.isConquestOptOut());
    }

    /**
     * How far the price has come down from its peak in the last 90 days, in
     * percent to one decimal. Zero rather than null when there is no drop, so
     * consumers can filter with a plain range.
     */
    BigDecimal priceDropPercent(Property property) {
        BigDecimal current = property.getPrice();
        if (current == null || current.signum() <= 0 || property.getId() == null) {
            return BigDecimal.ZERO;
        }
        BigDecimal peak = priceChanges
                .peakPriceSince(property.getId(), clock.instant().minus(PRICE_DROP_WINDOW))
                .orElse(null);
        if (peak == null || peak.compareTo(current) <= 0) {
            return BigDecimal.ZERO;
        }
        return peak.subtract(current).multiply(BigDecimal.valueOf(100)).divide(peak, 1, RoundingMode.HALF_UP);
    }
}
