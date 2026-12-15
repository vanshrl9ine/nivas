package com.nivas.listingref;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.contracts.events.EventEnvelope;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.events.Topics;
import com.nivas.messaging.EventCodec;
import com.nivas.messaging.InboxGuard;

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

    public ListingReplicaListener(EventCodec codec, InboxGuard inbox, ListingRefRepository listings) {
        this.codec = codec;
        this.inbox = inbox;
        this.listings = listings;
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
        if (ref.apply(snapshot)) {
            listings.save(ref);
        }
    }
}
