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
 * The publish gate, decided from local data.
 *
 * <p>Limits come from the entitlement replica, usage from this service's own
 * listings. Counting what is live rather than what was ever created means
 * archiving a listing genuinely frees a slot: the free tier is "one at a time",
 * not "one, ever". A listing hidden by reports still counts (B1-W2-9): it goes
 * back live if the reports are dismissed, and must have a place to go back to.
 *
 * <p>The replica trails a purchase by about a second, so a refusal is first
 * checked with monetization-service (W3-QA1-BE1-3).
 */
@Component
public class ListingQuota {

    /** Everyone is on a plan, always: no row means the free tier. */
    /** The free plan's code, as monetization-service names it in entitlement events. */
    static final String FREE_PACKAGE = "FREE_LISTING";
    static final int FREE_LISTING_LIMIT = 1;

    private final SellerEntitlementRepository entitlements;
    private final SellerProfileRepository profiles;
    private final PropertyRepository properties;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final EntitlementClient billing;

    public ListingQuota(SellerEntitlementRepository entitlements, SellerProfileRepository profiles,
            PropertyRepository properties, JdbcTemplate jdbc, Clock clock, EntitlementClient billing) {
        this.entitlements = entitlements;
        this.profiles = profiles;
        this.properties = properties;
        this.jdbc = jdbc;
        this.clock = clock;
        this.billing = billing;
    }

    @Transactional(readOnly = true)
    public Quota of(UUID sellerId) {
        var entitlement = entitlements.findById(sellerId)
                .filter(e -> e.isCurrent(clock.instant()))
                .orElse(null);
        String plan = entitlement == null ? FREE_PACKAGE : entitlement.getPackageCode();
        int allowed = entitlement == null ? FREE_LISTING_LIMIT : entitlement.getListingLimit();
        long used = properties.countByOwnerIdAndStatus(sellerId, PropertyStatus.ACTIVE)
                + properties.countByOwnerIdAndStatusAndHeldForReviewAtIsNotNull(sellerId,
                        PropertyStatus.PENDING_REVIEW);
        return quota(plan, allowed, used);
    }

    private static Quota quota(String plan, int allowed, long used) {
        return new Quota(plan, allowed, used, Math.max(0, allowed - used));
    }

    /**
     * One transaction at a time per seller, until it ends. Whatever is read
     * after this sees what the previous holder committed. Take it before any
     * row lock on the seller's listings, as {@code archiveAllOf} does, or the
     * two can deadlock.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lock(UUID sellerId) {
        jdbc.queryForObject("SELECT 1 FROM (SELECT pg_advisory_xact_lock(?)) AS locked", Integer.class,
                lockKey(sellerId));
    }

    /**
     * Must run inside the transaction that writes the listing. A seller's
     * access token outlives their account by up to 15 minutes.
     *
     * <p>Disabling a seller archives their listings under the same lock. So
     * either this transaction commits first and the archive finds its listing,
     * or it waits here and then sees the seller disabled.
     *
     * @throws SellerDisabled 403 {@code seller_disabled}
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void requireEnabled(UUID sellerId) {
        lock(sellerId);
        if (profiles.existsByUserIdAndEnabledFalse(sellerId)) {
            throw new SellerDisabled();
        }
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
        lock(sellerId);
        Quota quota = of(sellerId);
        if (quota.remaining() > 0) {
            return quota;
        }
        // Used for this decision only. Writing it to the replica would race the event that is about to do so.
        Quota latest = billing.current(sellerId)
                .map(e -> quota(e.packageCode(), e.listingLimit(), quota.used())).orElse(quota);
        if (latest.remaining() > 0) {
            return latest;
        }
        throw new PlanLimitReached(latest.plan(), latest.allowed(), latest.used());
    }

    /** One advisory-lock key per seller. A collision only serialises two sellers' writes. */
    private static long lockKey(UUID sellerId) {
        return sellerId.getMostSignificantBits() ^ sellerId.getLeastSignificantBits();
    }

    /** A plan's listing allowance. Plans no longer carry a verified badge (DEC-05). */
    public record Quota(String plan, int allowed, long used, long remaining) {
    }
}
