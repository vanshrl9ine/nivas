package com.nivas.listingref;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.contracts.events.EventEnvelope;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.contracts.events.Topics;
import com.nivas.billing.lifecycle.BillingNotices;
import com.nivas.messaging.EventCodec;
import com.nivas.messaging.InboxGuard;
import com.nivas.placement.PlacementReleaseService;

/**
 * Keeps {@code listing_ref} in step with listing-service.
 *
 * <p>One transaction per event: inbox row, replica upsert, commit. A redelivery
 * finds its inbox row and does nothing; an out-of-order older snapshot is
 * refused by the version check in {@link ListingRef#apply}. Between the two the
 * replica converges on the newest committed listing whatever Kafka does.
 */
@Component
public class ListingReplicaListener {

    static final String CONSUMER = "listing-ref";

    private final EventCodec codec;
    private final InboxGuard inbox;
    private final ListingRefRepository listings;
    private final PlacementReleaseService releases;
    private final BillingNotices notices;

    public ListingReplicaListener(EventCodec codec, InboxGuard inbox, ListingRefRepository listings,
            PlacementReleaseService releases, BillingNotices notices) {
        this.notices = notices;
        this.codec = codec;
        this.inbox = inbox;
        this.listings = listings;
        this.releases = releases;
    }

    @KafkaListener(topics = Topics.LISTING, groupId = "monetization-service.listings")
    @Transactional
    public void onListing(String message) {
        EventEnvelope event = codec.read(message);
        if (!EventTypes.LISTING_CHANGED.equals(event.type())
                || !inbox.firstDelivery(event.eventId(), CONSUMER)) {
            return;
        }
        ListingSnapshot snapshot = codec.payload(event, ListingSnapshot.class);
        if (snapshot.id() == null || snapshot.ownerId() == null || snapshot.status() == null) {
            throw new EventCodec.MalformedEventException("listing.changed without id, owner or status", null);
        }
        ListingRef ref = listings.findById(snapshot.id()).orElseGet(() -> new ListingRef(snapshot.id()));
        boolean wasLive = ref.isActive();
        if (ref.apply(snapshot)) {
            listings.saveAndFlush(ref);
            // DEC-96 (amends DEC-55): a review hold only pauses the listing's
            // placements; a close gives them back (BE2-04); going live again
            // ends any pause and credits the held days.
            if (ref.getStatus() == PropertyStatus.PENDING_REVIEW) {
                releases.pauseForListing(ref.getId());
            } else if (!ref.isActive()) {
                releases.releaseForListing(ref.getId());
            } else {
                releases.resumeForListing(ref.getId());
                if (!wasLive) {
                    // Going live may have used the seller's last listing slot (BE2-22).
                    notices.quotaReachedIfFull(ref.getOwnerId());
                }
            }
        }
    }
}
