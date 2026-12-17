package com.nivas.placement;

import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.billing.BillingConflictException;
import com.nivas.billing.ListingNotEligibleException;
import com.nivas.billing.PaymentOrderRepository;
import com.nivas.billing.creditnote.CreditNoteService;
import com.nivas.billing.creditnote.CreditNoteService.CreditNote;
import com.nivas.billing.domain.PaymentOrder;
import com.nivas.common.exception.NotFoundException;
import com.nivas.listingref.ListingRef;
import com.nivas.listingref.ListingRefRepository;
import com.nivas.placement.domain.Placement;
import com.nivas.placement.domain.Placement.ReleaseReason;
import com.nivas.placement.domain.PlacementStatus;
import com.nivas.placement.domain.Surface;

/**
 * A buyer's own management of a running boost (F-09, BE2-20): move it to
 * another of their live listings in the same scope, or end it early.
 *
 * <p>Only the buyer of the placement's order may do either; anyone else, and a
 * placement that does not exist, is 404, so placement ids cannot be probed. A
 * move keeps everything that was sold (surface, scope, slot, end date) and
 * changes only which listing fills the slot, from today. Serving picks it up
 * with its next read of the live placements (search caches them for 30 s).
 */
@Service
public class BoostManagementService {

    private static final Logger log = LoggerFactory.getLogger(BoostManagementService.class);

    private final PlacementRepository placements;
    private final PlacementService placementService;
    private final PaymentOrderRepository orders;
    private final ListingRefRepository listings;
    private final CreditNoteService creditNotes;
    private final JdbcClient jdbc;

    public BoostManagementService(PlacementRepository placements, PlacementService placementService,
            PaymentOrderRepository orders, ListingRefRepository listings, CreditNoteService creditNotes,
            JdbcClient jdbc) {
        this.placements = placements;
        this.placementService = placementService;
        this.orders = orders;
        this.listings = listings;
        this.creditNotes = creditNotes;
        this.jdbc = jdbc;
    }

    /** What a move or an end left behind. */
    public record Outcome(Placement placement, Optional<CreditNote> creditNote) {
    }

    /**
     * Moves a running (or booked, still to start) placement to another listing.
     *
     * @throws NotFoundException           not the caller's placement, or the target is not the caller's
     * @throws ListingNotEligibleException the target is not live
     * @throws BillingConflictException    {@code scope_mismatch}, {@code already_promoted} or
     *                                     {@code placement_not_active}
     */
    @Transactional
    public Outcome move(UUID placementId, UUID targetListingId, UUID userId) {
        Placement placement = ownedPlacement(placementId, userId);
        LocalDate today = placementService.today();
        requireRunning(placement, today);

        ListingRef target = listings.findById(targetListingId)
                .filter(ref -> userId.equals(ref.getOwnerId()))
                .orElseThrow(() -> NotFoundException.of("Listing", targetListingId));
        if (!target.isActive()) {
            throw new ListingNotEligibleException("Only a live listing can be promoted; this one is "
                    + target.getStatus());
        }
        String targetScope = scopeOf(placement.getSurface(), target);
        if (!placement.getScopeKey().equals(targetScope)) {
            throw new BillingConflictException(BillingConflictException.SCOPE_MISMATCH,
                    "This boost was bought for " + describe(placement)
                            + "; it can only move to a listing there");
        }
        if (target.getId().equals(placement.getPropertyId()) || holdsSurface(target.getId(), placement.getSurface())) {
            throw new BillingConflictException(BillingConflictException.ALREADY_PROMOTED,
                    "That listing is already promoted on " + placement.getSurface());
        }

        LocalDate from = today.isAfter(placement.getStartsOn()) ? today : placement.getStartsOn();
        // A move ends a review-hold pause; the held days are credited on the
        // row that was paused (DEC-96 e). The new row runs unpaused.
        if (placement.getPausedFrom() != null) {
            creditNotes.creditHold(placement, placement.getPausedFrom(), from);
            placement.endPause();
        }
        placement.moveAway(from);
        placements.saveAndFlush(placement);
        // The same slot and dates, now for the target: the old row is no longer
        // ACTIVE, so the exclusion constraint lets the new one take it.
        UUID movedId = jdbc.sql("""
                INSERT INTO placements (property_id, order_id, package_id, surface, scope_key, slot_index,
                    starts_on, ends_on, moved_from)
                VALUES (:property, :order, :package, :surface, :scope, :slot, :from, :to, :movedFrom)
                RETURNING id
                """)
                .param("property", target.getId())
                .param("order", placement.getOrderId())
                .param("package", placement.getPackageId())
                .param("surface", placement.getSurface().name())
                .param("scope", placement.getScopeKey())
                .param("slot", placement.getSlotIndex())
                .param("from", from)
                .param("to", placement.getEndsOn())
                .param("movedFrom", placement.getId())
                .query(UUID.class)
                .single();
        log.info("Placement {} on {} moved from listing {} to {} from {}; it continues as {}", placement.getId(),
                placement.getSurface(), placement.getPropertyId(), target.getId(), from, movedId);
        return new Outcome(placements.findById(movedId).orElseThrow(), Optional.empty());
    }

    /**
     * Ends a placement from today and credits the days it will not run.
     *
     * @throws NotFoundException        not the caller's placement
     * @throws BillingConflictException {@code placement_not_active} when it already ended
     */
    @Transactional
    public Outcome end(UUID placementId, UUID userId) {
        Placement placement = ownedPlacement(placementId, userId);
        LocalDate today = placementService.today();
        requireRunning(placement, today);
        // A paused placement is credited from its first held day (DEC-96 e).
        LocalDate creditFrom = placement.getPausedFrom() != null && placement.getPausedFrom().isBefore(today)
                ? placement.getPausedFrom() : today;
        placement.release(today, ReleaseReason.OWNER_ENDED);
        placement.endPause();
        placements.saveAndFlush(placement);
        Optional<CreditNote> note = creditNotes.creditRelease(placement, creditFrom,
                ReleaseReason.OWNER_ENDED.name());
        log.info("Placement {} on {} ended early by its buyer from {}", placement.getId(), placement.getSurface(),
                today);
        return new Outcome(placement, note);
    }

    private Placement ownedPlacement(UUID placementId, UUID userId) {
        return placements.findById(placementId)
                .filter(p -> p.getOrderId() != null)
                .filter(p -> orders.findById(p.getOrderId()).map(PaymentOrder::getUserId).filter(userId::equals)
                        .isPresent())
                .orElseThrow(() -> NotFoundException.of("Placement", placementId));
    }

    private static void requireRunning(Placement placement, LocalDate today) {
        if (placement.getStatus() != PlacementStatus.ACTIVE || placement.daysLeftFrom(today) == 0) {
            throw new BillingConflictException(BillingConflictException.PLACEMENT_NOT_ACTIVE,
                    "This boost is no longer running");
        }
    }

    private boolean holdsSurface(UUID listingId, Surface surface) {
        LocalDate today = placementService.today();
        return placements.findByPropertyIdAndStatus(listingId, PlacementStatus.ACTIVE).stream()
                .anyMatch(p -> p.getSurface() == surface && p.daysLeftFrom(today) > 0);
    }

    /** The scope key this listing would be booked under on this surface (as checkout does it). */
    static String scopeOf(Surface surface, ListingRef listing) {
        return switch (surface.getScopeType()) {
            case NONE -> "";
            case CITY -> surface.scopeKey(listing.getCitySlug());
            case LOCALITY -> surface.scopeKey(listing.getLocalitySlug());
        };
    }

    private static String describe(Placement placement) {
        return placement.getScopeKey().isEmpty() ? "all of India" : placement.getScopeKey();
    }
}
