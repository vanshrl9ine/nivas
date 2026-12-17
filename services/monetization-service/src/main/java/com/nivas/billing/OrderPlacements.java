package com.nivas.billing;

import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

import org.springframework.stereotype.Component;

import com.nivas.billing.domain.PaymentOrder;
import com.nivas.billing.dto.BillingDtos.OrderPlacement;
import com.nivas.listingref.ListingRef;
import com.nivas.listingref.ListingRefRepository;
import com.nivas.placement.PlacementRepository;
import com.nivas.placement.PlacementService;
import com.nivas.placement.domain.Placement;
import com.nivas.placement.domain.PlacementStatus;
import com.nivas.placement.domain.Surface;

/** The placements of an order as the order page shows them (§3.14, BE2-04). */
@Component
public class OrderPlacements {

    private final PlacementRepository placements;
    private final PlacementService placementService;
    private final ListingRefRepository listings;

    public OrderPlacements(PlacementRepository placements, PlacementService placementService,
            ListingRefRepository listings) {
        this.placements = placements;
        this.placementService = placementService;
        this.listings = listings;
    }

    public List<OrderPlacement> of(PaymentOrder order) {
        List<Placement> booked = placements.findByOrderId(order.getId());
        if (booked.isEmpty()) {
            return List.of();
        }
        LocalDate today = placementService.today();
        Optional<ListingRef> listing = order.getPropertyId() == null ? Optional.empty()
                : listings.findById(order.getPropertyId());
        return booked.stream()
                .sorted(Comparator.comparing((Placement p) -> p.getSurface().name())
                        .thenComparing(Placement::getSlotIndex).thenComparing(Placement::getStartsOn))
                .map(p -> new OrderPlacement(p.getId(), p.getPropertyId(), p.getSurface().name(), p.getScopeKey(),
                        scopeName(p, listing), p.getStartsOn(), p.getEndsOn(), status(p, today), p.getReleasedOn(),
                        p.getReleaseReason() == null ? null : p.getReleaseReason().name(), p.getMovedOn(),
                        p.getMovedFrom(), p.getPausedFrom()))
                .toList();
    }

    /** The scope an order booked, for the buyer to see what they pay for (DEC-61). */
    public record BookedScope(String key, String name) {
    }

    /**
     * {@code scopeKey} is what the order booked (null for a listing pack);
     * {@code scopeName} reads it in words, "All India" for a national
     * surface, from the listing the order promoted.
     */
    public BookedScope scopeOf(PaymentOrder order) {
        var surfaces = order.getSalesPackage().getSlotsPerSurface().keySet();
        if (surfaces.isEmpty()) {
            return new BookedScope(null, null);
        }
        String key = order.getCity();
        if (key == null) {
            return new BookedScope(null, "All India");
        }
        Optional<ListingRef> listing = order.getPropertyId() == null ? Optional.empty()
                : listings.findById(order.getPropertyId());
        String name = listing.map(ref -> key.equals(ref.getLocalitySlug()) && ref.getLocalityName() != null
                ? (ref.getCity() == null ? ref.getLocalityName() : ref.getLocalityName() + ", " + ref.getCity())
                : key.equals(ref.getCitySlug()) && ref.getCity() != null ? ref.getCity() : key)
                .orElse(key);
        return new BookedScope(key, name);
    }

    public static String status(Placement placement, LocalDate today) {
        if (placement.getStatus() == PlacementStatus.MOVED) {
            return "MOVED";
        }
        if (placement.getStatus() == PlacementStatus.RELEASED || placement.getStatus() == PlacementStatus.CANCELLED) {
            return "RELEASED";
        }
        if (placement.getStatus() == PlacementStatus.EXPIRED
                || placement.getEndsOn() != null && !placement.getEndsOn().isAfter(today)) {
            return "ENDED";
        }
        return "LIVE";
    }

    /** "Koramangala, Bengaluru", "Bengaluru" or "All India", from the listing the order promoted. */
    public static String scopeName(Placement placement, Optional<ListingRef> listing) {
        Surface.ScopeType type = placement.getSurface().getScopeType();
        if (type == Surface.ScopeType.NONE) {
            return "All India";
        }
        if (listing.isEmpty()) {
            return placement.getScopeKey();
        }
        ListingRef ref = listing.get();
        if (type == Surface.ScopeType.LOCALITY) {
            if (ref.getLocalityName() != null && placement.getScopeKey().equals(ref.getLocalitySlug())) {
                return ref.getCity() == null ? ref.getLocalityName() : ref.getLocalityName() + ", " + ref.getCity();
            }
            return placement.getScopeKey();
        }
        return ref.getCity() != null && placement.getScopeKey().equals(ref.getCitySlug())
                ? ref.getCity() : placement.getScopeKey();
    }
}
