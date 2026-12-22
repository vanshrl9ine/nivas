package com.nivas.seller;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * listing-service's copy of what a seller has paid for.
 *
 * <p>monetization-service owns subscriptions; this row is a replica fed by
 * {@code billing.entitlement-changed}. Keeping it here means publishing within
 * the limits held here never calls billing: if billing is down, sellers can
 * still publish within the limits they already have.
 *
 * <p>The cost is a short lag after a purchase (ADR 0008), so {@link ListingQuota}
 * asks billing before it refuses. {@code asOf} keeps a
 * late, older event from overwriting a newer one.
 */
@Entity
@Table(name = "seller_entitlements")
public class SellerEntitlement {

    @Id
    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "package_code", nullable = false, length = 48)
    private String packageCode;

    @Column(name = "listing_limit", nullable = false)
    private int listingLimit;

    @Column(name = "auto_verify", nullable = false)
    private boolean autoVerify;

    @Column(name = "valid_until")
    private Instant validUntil;

    @Column(name = "as_of", nullable = false)
    private Instant asOf;

    /** The producer's per-seller version; 0 until a versioned event arrives. */
    @Column(name = "source_version", nullable = false)
    private long sourceVersion;

    protected SellerEntitlement() {
    }

    public SellerEntitlement(UUID userId) {
        this.userId = userId;
        this.asOf = Instant.EPOCH;
    }

    /**
     * Applies a change unless it is older than what is held.
     *
     * <p>Versioned events are ordered by version alone. {@code occurredAt} is
     * only a fallback for an unversioned (version 0) event, such as one
     * published before versions existed; it trusts the producer's clock.
     *
     * @return false when the change is older than what is already held
     */
    public boolean apply(String packageCode, int listingLimit, boolean autoVerify, Instant validUntil,
            Instant occurredAt, long version) {
        boolean stale = version > 0
                ? version <= sourceVersion
                : sourceVersion > 0 || occurredAt.isBefore(asOf);
        if (stale) {
            return false;
        }
        if (version > 0) {
            this.sourceVersion = version;
        }
        this.packageCode = packageCode;
        this.listingLimit = listingLimit;
        this.autoVerify = autoVerify;
        this.validUntil = validUntil;
        this.asOf = occurredAt;
        return true;
    }

    /** A lapsed paid plan reverts to the free tier without waiting for an event. */
    public boolean isCurrent(Instant now) {
        return validUntil == null || validUntil.isAfter(now);
    }

    public UUID getUserId() {
        return userId;
    }

    public String getPackageCode() {
        return packageCode;
    }

    public int getListingLimit() {
        return listingLimit;
    }

    /**
     * Replicated from monetization's event for completeness. Listing ignores it:
     * a paid plan no longer grants the verified badge (DEC-05, BE1-09).
     */
    public boolean isAutoVerify() {
        return autoVerify;
    }

    public Instant getValidUntil() {
        return validUntil;
    }
}
