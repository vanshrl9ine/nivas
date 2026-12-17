package com.nivas.seller;

import com.nivas.contracts.listing.*;
import java.time.Clock;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.catalog.PropertyRepository;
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
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public ListingQuota(SellerEntitlementRepository entitlements, PropertyRepository properties, JdbcTemplate jdbc,
            Clock clock) {
        this.entitlements = entitlements;
        this.properties = properties;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public Quota of(UUID sellerId) {
        var entitlement = entitlements.findById(sellerId)
                .filter(e -> e.isCurrent(clock.instant()))
                .orElse(null);
        String plan = entitlement == null ? FREE_PACKAGE : entitlement.getPackageCode();
        int allowed = entitlement == null ? FREE_LISTING_LIMIT : entitlement.getListingLimit();
        long used = properties.countByOwnerIdAndStatus(sellerId, PropertyStatus.ACTIVE);
        return new Quota(plan, allowed, used, Math.max(0, allowed - used));
    }

    /**
     * Must run inside the transaction that publishes the listing.
     *
     * <p>Count-then-publish is a race: six concurrent publishes all counted
     * zero live listings and all went live on a one-listing plan (API-2). A
     * per-seller advisory lock, held until the publishing transaction ends,
     * serialises them; each later one counts after the earlier commit.
     *
     * @throws PlanLimitReached when the plan is full: 409 {@code plan_limit_reached}, with a detail that says
     *                           what to do about it and never mentions upgrading (DEC-112 c)
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Quota requireCapacity(UUID sellerId) {
        jdbc.queryForObject("SELECT 1 FROM (SELECT pg_advisory_xact_lock(?)) AS locked", Integer.class,
                lockKey(sellerId));
        Quota quota = of(sellerId);
        if (quota.remaining() > 0) {
            return quota;
        }
        throw new PlanLimitReached(quota.plan(), quota.allowed(), quota.used());
    }

    /** One advisory-lock key per seller. A collision only serialises two sellers' publishes. */
    private static long lockKey(UUID sellerId) {
        return sellerId.getMostSignificantBits() ^ sellerId.getLeastSignificantBits();
    }

    /** A plan's listing allowance. Plans no longer carry a verified badge (DEC-05). */
    public record Quota(String plan, int allowed, long used, long remaining) {
    }
}
