package com.nivas.contracts.events;

import java.time.Instant;
import java.util.UUID;

/**
 * An enquiry, as analytics and notifications need it.
 *
 * <p>The buyer's message and contact details are left out on purpose: they are
 * personal data that only the listing's owner may see, and only lead-service
 * serves them. A notification links to the lead rather than quoting it.
 *
 * @param firstRespondedAt when the seller first moved the lead out of NEW; the
 *                         basis of the response-time metric
 */
public record LeadEvent(
        UUID leadId,
        UUID listingId,
        UUID ownerId,
        UUID seekerId,
        String status,
        String listingTitle,
        String city,
        Instant createdAt,
        Instant firstRespondedAt) {
}
