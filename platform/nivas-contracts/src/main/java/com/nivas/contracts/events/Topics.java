package com.nivas.contracts.events;

/**
 * Every Kafka topic in the system, in one place.
 *
 * <p>Names carry a major version. A breaking change to a payload is published on
 * a new topic ({@code .v2}) alongside the old one until every consumer has moved,
 * instead of being deployed in lock-step — the one thing a service split must not
 * require.
 *
 * <p>Each topic has exactly one producing service. Ownership is in the comment
 * because a topic two services write to has no owner at all.
 */
public final class Topics {

    /** listing-service. Full listing snapshot on every visible change. Key: listing id. */
    public static final String LISTING = "nivas.listing.v1";

    /** listing-service. One record per de-duplicated detail-page view. Key: listing id. */
    public static final String LISTING_VIEWS = "nivas.listing-views.v1";

    /** identity-service. Account created or changed. Key: user id. */
    public static final String USER = "nivas.user.v1";

    /** lead-service. Enquiries and their lifecycle. Key: listing id. */
    public static final String LEAD = "nivas.lead.v1";

    /** monetization-service. Entitlements, paid orders, placements. Key: user id. */
    public static final String BILLING = "nivas.billing.v1";

    /**
     * Any service may ask for a message to be delivered; notification-service
     * owns delivery. This is the one topic with many producers, which is why it
     * carries commands ("please send") rather than facts, and why the payload is
     * a template id plus parameters rather than rendered text.
     */
    public static final String NOTIFICATION = "nivas.notification.v1";

    /**
     * notification-service today (EMAIL impressions of sponsored homes in alerts).
     * Counted impressions and clicks on paid placements, consumed by
     * analytics-service. Key: placement id. Payload: {@link PromotionEvent}.
     */
    public static final String PROMOTION = "nivas.promotion.v1";

    /** Suffix of the dead-letter topic for any of the above. */
    public static final String DEAD_LETTER_SUFFIX = ".DLT";

    private Topics() {
    }
}
