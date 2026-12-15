package com.nivas.contracts.events;

import java.time.Instant;
import java.util.UUID;

/**
 * What a seller is currently allowed to do.
 *
 * <p>Sent whenever a subscription starts or lapses, with the <em>resulting</em>
 * totals rather than a delta, so a consumer that missed an event is corrected by
 * the next one instead of drifting forever.
 *
 * @param packageCode  the plan that produced these limits, for messages
 * @param listingLimit how many listings may be ACTIVE at once
 * @param autoVerify   whether publishing grants the verified badge
 * @param validUntil   earliest expiry among the active subscriptions, or null on
 *                     the free tier
 */
public record EntitlementChanged(
        UUID userId,
        String packageCode,
        int listingLimit,
        boolean autoVerify,
        Instant validUntil) {
}
