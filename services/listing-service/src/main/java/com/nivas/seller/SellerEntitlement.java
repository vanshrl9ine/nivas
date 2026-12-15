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
 * {@code billing.entitlement-changed}. Keeping it here means publishing a
 * listing never makes a synchronous call to billing: if billing is down,
 * sellers can still publish within the limits they already have.
 *
 * <p>The cost is a short lag after a purchase (ADR 0008). {@code asOf} keeps a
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

    protected SellerEntitlement() {
    }

    public SellerEntitlement(UUID userId) {
        this.userId = userId;
        this.asOf = Instant.EPOCH;
    }

    /** @return false when {@code occurredAt} is older than what is already held */
    public boolean apply(String packageCode, int listingLimit, boolean autoVerify, Instant validUntil,
            Instant occurredAt) {
        if (occurredAt.isBefore(asOf)) {
            return false;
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

    public boolean isAutoVerify() {
        return autoVerify;
    }

    public Instant getValidUntil() {
        return validUntil;
    }
}
