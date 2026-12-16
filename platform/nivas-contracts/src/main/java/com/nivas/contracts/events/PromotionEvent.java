package com.nivas.contracts.events;

import java.time.Instant;
import java.util.UUID;

/**
 * One counted impression or click on a paid placement.
 *
 * <p>Published on {@link Topics#PROMOTION}, keyed by placement id, so one
 * placement's counts stay in order on one partition. analytics-service is the
 * only consumer and keeps the daily aggregates. Today the producer is
 * notification-service, for EMAIL impressions when an alert carrying a sponsored
 * home is sent; web and in-app events reach analytics through its beacon and are
 * not sent here.
 *
 * <p>Carries no viewer data at all: no user id, cookie, address or IP.
 *
 * @param eventId     unique per event; a redelivery keeps it
 * @param placementId the placement (monetization) the impression or click is for;
 *                    also the Kafka key
 * @param surface     the placement surface name, e.g. {@code SEARCH_TOP} or
 *                    {@code ALERT_EMAIL}; a string so a new surface never breaks
 *                    a consumer
 * @param listingId   the promoted listing
 * @param scopeKey    the placement's scope: a city slug, a global locality slug,
 *                    or {@code ""} for national surfaces
 * @param type        IMPRESSION or CLICK
 * @param channel     WEB, INAPP or EMAIL
 * @param occurredAt  when the impression or click happened
 * @param dedupeKey   what analytics de-duplicates redeliveries on; for EMAIL it
 *                    is the notification delivery id. Null when the producer has
 *                    none, in which case {@code eventId} is used
 */
public record PromotionEvent(
        UUID eventId,
        UUID placementId,
        String surface,
        UUID listingId,
        String scopeKey,
        Type type,
        Channel channel,
        Instant occurredAt,
        String dedupeKey) {

    /** What happened to the promoted card. */
    public enum Type {
        IMPRESSION,
        CLICK
    }

    /** Where the promoted card was shown. */
    public enum Channel {
        WEB,
        INAPP,
        EMAIL
    }

    /** The key analytics de-duplicates on: {@code dedupeKey}, else the event id. */
    public String effectiveDedupeKey() {
        if (dedupeKey != null && !dedupeKey.isBlank()) {
            return dedupeKey;
        }
        return eventId == null ? null : eventId.toString();
    }
}
