package com.nivas.internal;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.placement.PlacementService;
import com.nivas.placement.domain.Placement;
import com.nivas.placement.domain.Surface;

import io.swagger.v3.oas.annotations.Hidden;

/**
 * Service-to-service reads of placement inventory. Requires a token with
 * {@code scope=internal} (enforced for {@code /internal/**} by the shared
 * security config) and is not routed by the gateway.
 *
 * <p>Callers treat these as optional enrichment — a home feed without its
 * promoted rail is still a feed — so they must stay cheap: one indexed query
 * plus one primary-key lookup into the listing replica, no outbound calls.
 */
@Hidden
@RestController
@RequestMapping("/internal/placements")
public class InternalPlacementController {

    private final PlacementService placements;

    public InternalPlacementController(PlacementService placements) {
        this.placements = placements;
    }

    /**
     * What search-service renders on the home pages: the listings holding a
     * surface today, best slot first, minus listings that are no longer live.
     *
     * @param scope the city slug, or the global locality slug for locality
     *              surfaces (a display name is normalised to its slug); omit
     *              for national surfaces
     */
    @GetMapping("/live")
    public LivePlacements live(@RequestParam Surface surface, @RequestParam(required = false) String scope) {
        LocalDate today = placements.today();
        // Keys are slugs (BE2-14): "Bengaluru" and "bengaluru" read the same
        // partition, and the answer names the key that was read.
        String key = scope == null || scope.isBlank() ? null : surface.scopeKey(scope);
        String effectiveScope = key == null || key.isEmpty() ? null : key;

        // A scoped surface with no scope has no partition to read; answer empty
        // rather than reading the "" partition, which belongs to nobody.
        List<Placement> servable = surface.isScoped() && effectiveScope == null
                ? List.of()
                : placements.servable(surface, effectiveScope, today);

        List<UUID> ids = servable.stream().map(Placement::getPropertyId).distinct().toList();
        List<LivePlacement> slots = servable.stream().map(LivePlacement::from).toList();

        boolean takenOver = surface == Surface.CITY_HOME_HERO && effectiveScope != null
                && placements.isTakenOver(effectiveScope, today);

        return new LivePlacements(surface.name(), effectiveScope, ids, slots, takenOver);
    }

    /** The placements panel in seller analytics: what a listing currently holds. */
    @GetMapping("/by-listing/{listingId}")
    public List<ListingPlacement> forListing(@PathVariable UUID listingId) {
        return placements.activeFor(listingId).stream()
                .map(ListingPlacement::from)
                .toList();
    }

    /**
     * {@code listingIds} is kept for callers written before {@code placements}
     * existed (backward compatible, §3.10): distinct listings in slot order.
     */
    public record LivePlacements(String surface, String scope, List<UUID> listingIds,
            List<LivePlacement> placements, boolean takenOver) {
    }

    /** One sold slot being served today; {@code endsOn} is exclusive, as booked. */
    public record LivePlacement(UUID placementId, UUID listingId, short slotIndex, LocalDate endsOn) {

        static LivePlacement from(Placement placement) {
            return new LivePlacement(placement.getId(), placement.getPropertyId(), placement.getSlotIndex(),
                    placement.getEndsOn());
        }
    }

    public record ListingPlacement(String surface, String scopeKey, short slotIndex, LocalDate startsOn,
            LocalDate endsOn) {

        static ListingPlacement from(Placement placement) {
            return new ListingPlacement(placement.getSurface().name(), placement.getScopeKey(),
                    placement.getSlotIndex(), placement.getStartsOn(), placement.getEndsOn());
        }
    }
}
