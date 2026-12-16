package com.nivas.placement;

import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.billing.creditnote.CreditNoteService;
import com.nivas.common.exception.NotFoundException;
import com.nivas.placement.domain.Placement;
import com.nivas.placement.domain.Placement.ReleaseReason;
import com.nivas.placement.domain.PlacementStatus;

/**
 * Ends placements early and credits the days not delivered (BE2-04, PL-1).
 *
 * <p>A listing that stops being ACTIVE is already out of serving through the
 * search index; releasing its placements gives the slots back to the market
 * from today, and the buyer a credit note for today onward. An admin cancel
 * does the same for one placement.
 */
@Service
public class PlacementReleaseService {

    private static final Logger log = LoggerFactory.getLogger(PlacementReleaseService.class);

    private final PlacementRepository placements;
    private final PlacementService placementService;
    private final CreditNoteService creditNotes;

    public PlacementReleaseService(PlacementRepository placements, PlacementService placementService,
            CreditNoteService creditNotes) {
        this.placements = placements;
        this.placementService = placementService;
        this.creditNotes = creditNotes;
    }

    /**
     * Releases every placement of a listing that is still to run.
     *
     * @return how many were released
     */
    @Transactional
    public int releaseForListing(UUID listingId) {
        List<Placement> active = placements.findByPropertyIdAndStatus(listingId, PlacementStatus.ACTIVE);
        int released = 0;
        for (Placement placement : active) {
            if (release(placement, ReleaseReason.LISTING_CLOSED)) {
                released++;
            }
        }
        if (released > 0) {
            log.info("Released {} placement(s) of listing {}: it is no longer live", released, listingId);
        }
        return released;
    }

    /**
     * An admin's cancel of one placement. Cancelling one that no longer holds a
     * slot changes nothing, so a teardown can be repeated safely.
     */
    @Transactional
    public void adminCancel(UUID placementId) {
        Placement placement = placements.findById(placementId)
                .orElseThrow(() -> NotFoundException.of("Placement", placementId));
        if (placement.getStatus() == PlacementStatus.ACTIVE && placement.daysLeftFrom(placementService.today()) == 0) {
            // Its period is over; the expiry job will retire it.
            return;
        }
        if (release(placement, ReleaseReason.ADMIN_CANCELLED)) {
            log.info("Admin cancelled placement {} on {}", placementId, placement.getSurface());
        }
    }

    private boolean release(Placement placement, ReleaseReason reason) {
        var today = placementService.today();
        if (placement.daysLeftFrom(today) == 0 || !placement.release(today, reason)) {
            return false;
        }
        placements.save(placement);
        creditNotes.creditRelease(placement, today, reason.name());
        return true;
    }
}
