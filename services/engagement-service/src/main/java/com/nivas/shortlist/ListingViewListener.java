package com.nivas.shortlist;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.nivas.contracts.events.EventEnvelope;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.ListingViewed;
import com.nivas.contracts.events.Topics;
import com.nivas.messaging.EventCodec;
import com.nivas.users.DeletedUsers;

/**
 * Builds recently-viewed trails from listing-service's view events.
 *
 * <p>No inbox and no transaction: nothing here writes to Postgres, and the Redis
 * write is idempotent by construction (a sorted-set add keyed by listing, keeping
 * the later time), so a redelivery changes nothing. A Redis failure propagates
 * so the platform error handler retries the record rather than losing it.
 */
@Component
public class ListingViewListener {

    private final EventCodec codec;
    private final RecentlyViewedService recentlyViewed;
    private final DeletedUsers deletedUsers;

    public ListingViewListener(EventCodec codec, RecentlyViewedService recentlyViewed, DeletedUsers deletedUsers) {
        this.codec = codec;
        this.recentlyViewed = recentlyViewed;
        this.deletedUsers = deletedUsers;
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
            // After the write, not before: DeletedUserListener clears the trail once the
            // deletion is committed, so one of the two always sees the other.
            if (deletedUsers.contains(view.viewerUserId())) {
                recentlyViewed.clearForUser(view.viewerUserId());
            }
        } else {
            recentlyViewed.recordForAnonymous(view.viewerKey(), view.listingId(), view.viewedAt());
        }
    }
}
