package com.nivas.shortlist;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.nivas.contracts.events.EventEnvelope;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.ListingViewed;
import com.nivas.contracts.events.Topics;
import com.nivas.messaging.EventCodec;

/**
 * Builds recently-viewed trails from listing-service's view events.
 *
 * <p>No inbox and no transaction: nothing here touches Postgres, and the Redis
 * write is idempotent by construction (a sorted-set add keyed by listing, keeping
 * the later time), so a redelivery changes nothing. A Redis failure propagates
 * so the platform error handler retries the record rather than losing it.
 */
@Component
public class ListingViewListener {

    private final EventCodec codec;
    private final RecentlyViewedService recentlyViewed;

    public ListingViewListener(EventCodec codec, RecentlyViewedService recentlyViewed) {
        this.codec = codec;
        this.recentlyViewed = recentlyViewed;
    }

    @KafkaListener(topics = Topics.LISTING_VIEWS, groupId = "engagement-service.recently-viewed")
    public void onView(String message) {
        EventEnvelope event = codec.read(message);
        if (!EventTypes.LISTING_VIEWED.equals(event.type())) {
            return;
        }
        ListingViewed view = codec.payload(event, ListingViewed.class);
        if (view.listingId() == null) {
            return;
        }
        if (view.viewerUserId() != null) {
            recentlyViewed.recordForUser(view.viewerUserId(), view.listingId(), view.viewedAt());
        } else {
            recentlyViewed.recordForAnonymous(view.viewerKey(), view.listingId(), view.viewedAt());
        }
    }
}
