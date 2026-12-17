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
 * @param version          the lead's committed row version. The envelope's
 *                         aggregate is the listing (so a listing's leads share
 *                         a partition), so its version cannot order one lead's
 *                         events; this does. 0 when unknown.
 * @param source           how the lead came in; ENQUIRY when the producer
 *                         predates the field
 * @param phoneVerified    whether the seeker's phone was OTP-verified when the
 *                         lead was made; false when unknown
 * @param promotionToken   the signed promotion token the web held when the
 *                         seeker arrived from a promoted card, copied without
 *                         interpretation; analytics verifies it. Null when
 *                         absent, and dropped (null) when longer than
 *                         {@link #MAX_PROMOTION_TOKEN_LENGTH}, since no genuine
 *                         token is that long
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
        Instant firstRespondedAt,
        long version,
        Source source,
        boolean phoneVerified,
        String promotionToken) {

    /** Longest promotion token carried; anything longer is not a token we issued. */
    public static final int MAX_PROMOTION_TOKEN_LENGTH = 512;

    /** How a lead was created. */
    public enum Source {
        /** The seeker sent an enquiry through the form. */
        ENQUIRY,
        /** The seeker revealed the seller's phone number. */
        CONTACT_REVEAL
    }

    public LeadEvent {
        if (source == null) {
            source = Source.ENQUIRY;
        }
        if (promotionToken != null
                && (promotionToken.isBlank() || promotionToken.length() > MAX_PROMOTION_TOKEN_LENGTH)) {
            promotionToken = null;
        }
    }

    /**
     * The pre-round-2 shape, kept so producers and tests written before the new
     * fields compile unchanged: an ENQUIRY, phone not known to be verified, no
     * promotion token.
     *
     * @deprecated use the canonical constructor and fill the round-2 fields.
     */
    @Deprecated
    public LeadEvent(
            UUID leadId,
            UUID listingId,
            UUID ownerId,
            UUID seekerId,
            String status,
            String listingTitle,
            String city,
            Instant createdAt,
            Instant firstRespondedAt,
            long version) {
        this(leadId, listingId, ownerId, seekerId, status, listingTitle, city, createdAt, firstRespondedAt, version,
                Source.ENQUIRY, false, null);
    }
}
