package com.nivas.placement;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.billing.creditnote.CreditNoteService;
import com.nivas.billing.creditnote.CreditNoteService.CreditNote;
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
    private final JdbcClient jdbc;

    public PlacementReleaseService(PlacementRepository placements, PlacementService placementService,
            CreditNoteService creditNotes, JdbcClient jdbc) {
        this.placements = placements;
        this.placementService = placementService;
        this.creditNotes = creditNotes;
        this.jdbc = jdbc;
    }

    /**
     * Releases every placement of a listing that is still to run, because the
     * listing closed (sold, rented, archived or taken down, expired, back to
     * draft). A placement paused by a review hold is credited from its first
     * held day; one whose period ran out during the hold gets its held days
     * (DEC-96 e, f).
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
        creditHoldsThatOutlivedTheirPlacements(listingId, placementService.today());
        if (released > 0) {
            log.info("Released {} placement(s) of listing {}: it is no longer live", released, listingId);
        }
        return released;
    }

    /**
     * The listing is held for review (DEC-96 a): its running placements stop
     * being delivered from today but keep their slots, and nothing is credited
     * yet.
     *
     * @return how many were paused
     */
    @Transactional
    public int pauseForListing(UUID listingId) {
        var today = placementService.today();
        int paused = 0;
        for (Placement placement : placements.findByPropertyIdAndStatus(listingId, PlacementStatus.ACTIVE)) {
            if (placement.daysLeftFrom(today) > 0 && placement.pause(today)) {
                placements.save(placement);
                paused++;
            }
        }
        if (paused > 0) {
            log.info("Paused {} placement(s) of listing {}: it is held for review", paused, listingId);
        }
        return paused;
    }

    /**
     * The hold is over and the listing is live again (DEC-96 d): each paused
     * placement resumes, with its end date unchanged, and is credited for the
     * held days up to today (none for a same-day restore). A placement whose
     * period ended during the hold is credited up to its end.
     *
     * @return how many credit notes were issued
     */
    @Transactional
    public int resumeForListing(UUID listingId) {
        int credited = 0;
        var today = placementService.today();
        for (Placement placement : placements.findByPropertyIdAndPausedFromIsNotNull(listingId)) {
            if (creditNotes.creditHold(placement, placement.getPausedFrom(), today).isPresent()) {
                credited++;
            }
            placement.endPause();
            placements.save(placement);
        }
        if (credited > 0) {
            log.info("Listing {} is live again after a hold; {} placement(s) credited for the held days",
                    listingId, credited);
        }
        return credited;
    }

    /**
     * Paused placements the release left alone, because their period ran out
     * during the hold (EXPIRED, or not yet swept): credit the held days up to
     * the end of the period and end the pause.
     */
    private void creditHoldsThatOutlivedTheirPlacements(UUID listingId, java.time.LocalDate today) {
        for (Placement placement : placements.findByPropertyIdAndPausedFromIsNotNull(listingId)) {
            creditNotes.creditHold(placement, placement.getPausedFrom(), today);
            placement.endPause();
            placements.save(placement);
        }
    }

    /** Recorded when an admin gives no reason (the §3.14 call has no body yet). */
    public static final String NO_REASON_GIVEN = "no reason given";

    /**
     * An admin's cancel of one placement. Cancelling one that no longer holds a
     * slot changes nothing, so a teardown can be repeated safely. A cancel that
     * releases the slot is written to {@code admin_audit} in the same
     * transaction, with the admin, the order and the credit note it issued
     * (review B2-W2-6).
     *
     * @param adminId the admin doing it, from their token
     * @param reason  why; {@link #NO_REASON_GIVEN} when not given
     */
    @Transactional
    public void adminCancel(UUID placementId, UUID adminId, String reason) {
        Placement placement = placements.findById(placementId)
                .orElseThrow(() -> NotFoundException.of("Placement", placementId));
        if (placement.getStatus() == PlacementStatus.ACTIVE && placement.daysLeftFrom(placementService.today()) == 0) {
            // Its period is over; the expiry job will retire it.
            return;
        }
        Optional<Optional<CreditNote>> released = releaseCrediting(placement, ReleaseReason.ADMIN_CANCELLED);
        if (released.isEmpty()) {
            return;
        }
        UUID creditNoteId = released.get().map(CreditNote::id).orElse(null);
        String why = reason == null || reason.isBlank() ? NO_REASON_GIVEN : reason.strip();
        jdbc.sql("""
                INSERT INTO admin_audit (actor_id, action, placement_id, order_id, credit_note_id, reason)
                VALUES (:actor, 'PLACEMENT_CANCELLED', :placement, :order, :creditNote, :reason)
                """)
                .param("actor", adminId)
                .param("placement", placementId)
                .param("order", placement.getOrderId())
                .param("creditNote", creditNoteId)
                .param("reason", why)
                .update();
        log.info("Admin {} cancelled placement {} on {} (credit note {})", adminId, placementId,
                placement.getSurface(), creditNoteId);
    }

    private boolean release(Placement placement, ReleaseReason reason) {
        return releaseCrediting(placement, reason).isPresent();
    }

    /**
     * @return empty when nothing was released; else the credit note, if one was
     *         owed. A paused placement is credited from its first held day
     *         (DEC-96 e); {@code released_on} is still today.
     */
    private Optional<Optional<CreditNote>> releaseCrediting(Placement placement, ReleaseReason reason) {
        var today = placementService.today();
        if (placement.daysLeftFrom(today) == 0 || !placement.release(today, reason)) {
            return Optional.empty();
        }
        var creditFrom = placement.getPausedFrom() != null && placement.getPausedFrom().isBefore(today)
                ? placement.getPausedFrom() : today;
        placement.endPause();
        placements.save(placement);
        return Optional.of(creditNotes.creditRelease(placement, creditFrom, reason.name()));
    }
}
