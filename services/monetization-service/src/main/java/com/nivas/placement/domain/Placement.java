package com.nivas.placement.domain;

import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;

import com.nivas.common.AuditableEntity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * One listing occupying one slot, for a period.
 *
 * <p>A booking that spans several slots is several rows. That is what lets an
 * audience maximizer be expressed as ordinary inventory: it books every slot on
 * the scopeKey home surfaces, and the exclusion constraint then makes it exclusive
 * without any code knowing the concept exists.
 *
 * <p>The period is stored as a Postgres {@code daterange} and mapped as two
 * columns here — Hibernate has no native range type, and the exclusion
 * constraint needs the real thing. Writes go through
 * {@code PlacementRepository.book}, which builds the range in SQL.
 */
@Entity
@Table(name = "placements")
public class Placement extends AuditableEntity {

    @Id
    @GeneratedValue
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "property_id", nullable = false)
    private UUID propertyId;

    @Column(name = "order_id")
    private UUID orderId;

    @Column(name = "package_id", nullable = false)
    private UUID packageId;

    @Enumerated(EnumType.STRING)
    @Column(name = "surface", nullable = false, length = 32)
    private Surface surface;

    /**
     * What this row's inventory is partitioned by: a scopeKey, a locality slug, or
     * the empty string for national surfaces. See {@link Surface#scopeKey}.
     */
    @Column(name = "scope_key", nullable = false, length = 80)
    private String scopeKey = "";

    @Column(name = "slot_index", nullable = false)
    private short slotIndex;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private PlacementStatus status = PlacementStatus.ACTIVE;

    /**
     * Read-only projections of the {@code period} daterange, so the entity can
     * report its dates without Hibernate needing to understand the type.
     */
    @Column(name = "starts_on", insertable = false, updatable = false)
    private LocalDate startsOn;

    @Column(name = "ends_on", insertable = false, updatable = false)
    private LocalDate endsOn;

    /** The first day not delivered, when {@link PlacementStatus#RELEASED}. */
    @Column(name = "released_on")
    private LocalDate releasedOn;

    @Enumerated(EnumType.STRING)
    @Column(name = "release_reason", length = 24)
    private ReleaseReason releaseReason;

    /** The first day it no longer ran, when {@link PlacementStatus#MOVED} to another listing (BE2-20). */
    @Column(name = "moved_on")
    private LocalDate movedOn;

    /** The placement this one continues, when it was moved here from another listing (BE2-20). */
    @Column(name = "moved_from")
    private UUID movedFrom;

    /**
     * The first day not delivered because the listing is held for review
     * (DEC-96); null when not paused. The placement keeps its slot meanwhile.
     */
    @Column(name = "paused_from")
    private LocalDate pausedFrom;

    /** Why a placement was released early. */
    public enum ReleaseReason {
        /** Its listing stopped being ACTIVE. */
        LISTING_CLOSED,
        /** An admin cancelled it (support, test teardown). */
        ADMIN_CANCELLED,
        /** Its buyer ended it early (BE2-20). */
        OWNER_ENDED
    }

    protected Placement() {
        // for JPA
    }

    public void cancel() {
        // The exclusion constraint only covers ACTIVE rows, so this genuinely
        // returns the slot to inventory rather than merely hiding it.
        this.status = PlacementStatus.CANCELLED;
    }

    /**
     * Ends the booking from {@code day} on and gives the slot back: only ACTIVE
     * rows hold inventory. The booked dates stay as sold.
     *
     * @return whether it was still holding its slot
     */
    public boolean release(LocalDate day, ReleaseReason reason) {
        if (status != PlacementStatus.ACTIVE) {
            return false;
        }
        this.status = PlacementStatus.RELEASED;
        this.releasedOn = day;
        this.releaseReason = reason;
        return true;
    }

    /**
     * Stops running from {@code day}, because the slot continues on another
     * listing (BE2-20). The booked dates stay as sold.
     *
     * @return whether it was still holding its slot
     */
    public boolean moveAway(LocalDate day) {
        if (status != PlacementStatus.ACTIVE) {
            return false;
        }
        this.status = PlacementStatus.MOVED;
        this.movedOn = day;
        return true;
    }

    /**
     * Pauses delivery from {@code day} while the listing is held (DEC-96). An
     * ACTIVE placement only; one already paused keeps its first held day.
     *
     * @return whether this call paused it
     */
    public boolean pause(LocalDate day) {
        if (status != PlacementStatus.ACTIVE || pausedFrom != null) {
            return false;
        }
        this.pausedFrom = day;
        return true;
    }

    /** Ends a pause (restore, release, move). */
    public void endPause() {
        this.pausedFrom = null;
    }

    public LocalDate getPausedFrom() {
        return pausedFrom;
    }

    /** Booked days in [{@code from}, {@code until}) within the period. */
    public int daysBetween(LocalDate from, LocalDate until) {
        if (startsOn == null || endsOn == null || from == null || until == null) {
            return 0;
        }
        LocalDate start = from.isAfter(startsOn) ? from : startsOn;
        LocalDate end = until.isBefore(endsOn) ? until : endsOn;
        return start.isBefore(end) ? (int) java.time.temporal.ChronoUnit.DAYS.between(start, end) : 0;
    }

    /** The first day not run, when it was released or moved before its end; null otherwise. */
    public LocalDate endedEarlyOn() {
        return releasedOn != null ? releasedOn : movedOn;
    }

    public LocalDate getMovedOn() {
        return movedOn;
    }

    public UUID getMovedFrom() {
        return movedFrom;
    }

    /** Booked days from {@code day} to the end, none if it ended before. */
    public int daysLeftFrom(LocalDate day) {
        if (startsOn == null || endsOn == null) {
            return 0;
        }
        LocalDate from = day.isAfter(startsOn) ? day : startsOn;
        return from.isBefore(endsOn) ? (int) java.time.temporal.ChronoUnit.DAYS.between(from, endsOn) : 0;
    }

    /** Booked days in all. */
    public int daysBooked() {
        return startsOn == null || endsOn == null ? 0
                : (int) java.time.temporal.ChronoUnit.DAYS.between(startsOn, endsOn);
    }

    public LocalDate getReleasedOn() {
        return releasedOn;
    }

    public ReleaseReason getReleaseReason() {
        return releaseReason;
    }

    public boolean isLiveOn(LocalDate day) {
        return status == PlacementStatus.ACTIVE
                && startsOn != null && endsOn != null
                && !day.isBefore(startsOn) && day.isBefore(endsOn);
    }

    public UUID getId() {
        return id;
    }

    public UUID getPropertyId() {
        return propertyId;
    }

    public UUID getOrderId() {
        return orderId;
    }

    public UUID getPackageId() {
        return packageId;
    }

    public Surface getSurface() {
        return surface;
    }

    public String getScopeKey() {
        return scopeKey;
    }

    public short getSlotIndex() {
        return slotIndex;
    }

    public PlacementStatus getStatus() {
        return status;
    }

    public LocalDate getStartsOn() {
        return startsOn;
    }

    public LocalDate getEndsOn() {
        return endsOn;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof Placement placement) || id == null) {
            return false;
        }
        return id.equals(placement.id);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(id);
    }
}
