package com.nivas.moderation;

import java.time.Instant;
import java.util.UUID;

/**
 * One visitor report, as moderators see it. Reporter identities are not part of
 * this view: moderators judge the listing, not the people who reported it.
 */
public record ListingReport(UUID id, UUID listingId, ReportReason reason, ReportStatus status, Instant createdAt,
        String details) {
}
