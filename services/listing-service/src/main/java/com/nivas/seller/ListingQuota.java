package com.nivas.seller;

import com.nivas.contracts.listing.*;
import java.time.Clock;
import java.util.UUID;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.catalog.PropertyRepository;
import com.nivas.common.exception.ConflictException;
import com.nivas.contracts.listing.PropertyStatus;

/**
 * The publish gate, decided entirely from local data.
 *
 * <p>Limits come from the entitlement replica, usage from this service's own
 * listings. Counting what is live rather than what was ever created means
 * archiving a listing genuinely frees a slot: the free tier is "one at a time",
 * not "one, ever".
 */
@Component
public class ListingQuota {

    /** Everyone is on a plan, always: no row means the free tier. */
    /** The free plan's code, as monetization-service names it in entitlement events. */
    static final String FREE_PACKAGE = "FREE_LISTING";
    static final int FREE_LISTING_LIMIT = 1;

    private final SellerEntitlementRepository entitlements;
    private final PropertyRepository properties;
    private final Clock clock;

    public ListingQuota(SellerEntitlementRepository entitlements, PropertyRepository properties, Clock clock) {
        this.entitlements = entitlements;
        this.properties = properties;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public Quota of(UUID sellerId) {
        var entitlement = entitlements.findById(sellerId)
                .filter(e -> e.isCurrent(clock.instant()))
                .orElse(null);
        String plan = entitlement == null ? FREE_PACKAGE : entitlement.getPackageCode();
        int allowed = entitlement == null ? FREE_LISTING_LIMIT : entitlement.getListingLimit();
        boolean autoVerify = entitlement != null && entitlement.isAutoVerify();
        long used = properties.countByOwnerIdAndStatus(sellerId, PropertyStatus.ACTIVE);
        return new Quota(plan, allowed, used, Math.max(0, allowed - used), autoVerify);
    }

    /**
     * @throws ConflictException when the plan is full, with a message that says
     *                           what to do about it
     */
    public Quota requireCapacity(UUID sellerId) {
        Quota quota = of(sellerId);
        if (quota.remaining() > 0) {
            return quota;
        }
        throw new ConflictException(
                ("Your %s allows %d live listing%s and you already have %d. "
                        + "Archive one, or upgrade to publish more.")
                        .formatted(FREE_PACKAGE.equals(quota.plan()) ? "free plan" : quota.plan() + " plan",
                                quota.allowed(), quota.allowed() == 1 ? "" : "s", quota.used()));
    }

    public record Quota(String plan, int allowed, long used, long remaining, boolean autoVerify) {
    }
}
