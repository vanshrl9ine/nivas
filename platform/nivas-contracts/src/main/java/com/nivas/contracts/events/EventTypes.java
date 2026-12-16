package com.nivas.contracts.events;

/** The {@code type} values carried by {@link EventEnvelope}. */
public final class EventTypes {

    // nivas.listing.v1
    /** Payload: {@link ListingSnapshot}. Sent on create, every visible edit, and every status change. */
    public static final String LISTING_CHANGED = "listing.changed";

    // nivas.listing-views.v1
    /** Payload: {@link ListingViewed}. */
    public static final String LISTING_VIEWED = "listing.viewed";

    // nivas.user.v1
    /** Payload: {@link UserChanged}. */
    public static final String USER_REGISTERED = "user.registered";
    public static final String USER_UPDATED = "user.updated";

    // nivas.lead.v1
    /** Payload: {@link LeadEvent}. */
    public static final String LEAD_CREATED = "lead.created";
    public static final String LEAD_UPDATED = "lead.updated";

    // nivas.billing.v1
    /** Payload: {@link EntitlementChanged}. */
    public static final String ENTITLEMENT_CHANGED = "billing.entitlement-changed";
    /** Payload: {@link OrderPaid}. */
    public static final String ORDER_PAID = "billing.order-paid";

    // nivas.notification.v1
    /** Payload: {@link NotificationRequested}. */
    public static final String NOTIFICATION_REQUESTED = "notification.requested";

    // nivas.promotion.v1
    /** Payload: {@link PromotionEvent}. */
    public static final String PROMOTION_RECORDED = "promotion.recorded";

    private EventTypes() {
    }
}
