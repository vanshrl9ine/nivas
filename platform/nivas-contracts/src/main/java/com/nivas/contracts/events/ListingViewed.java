package com.nivas.contracts.events;

import java.time.Instant;
import java.util.UUID;

/**
 * A de-duplicated detail-page view.
 *
 * <p>Views are deliberately <em>not</em> sent through the outbox: they are not
 * the result of a transaction, losing one is harmless, and putting the busiest
 * read in the product through a database write is what the Redis counter was
 * built to avoid. listing-service de-duplicates per viewer per 30 minutes and
 * fires this asynchronously.
 *
 * @param viewerUserId the signed-in viewer, or null for an anonymous one
 * @param viewerKey    stable per viewer: user id when signed in, else a hash of
 *                     the client address; never the raw address
 */
public record ListingViewed(
        UUID listingId,
        UUID ownerId,
        UUID viewerUserId,
        String viewerKey,
        String city,
        Instant viewedAt) {
}
