package com.nivas.listing;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
 * <p>One transaction per event: inbox row, replica write, commit. A redelivered
 * event finds its inbox row and does nothing; an out-of-order older snapshot is
 * absorbed by the version check in the upsert. An exception rolls both back and
 * the shared error handler retries, then dead-letters.
 */
@Component
public class ListingReplicaListener {

    static final String CONSUMER = "listing-ref";

    private static final Logger log = LoggerFactory.getLogger(ListingReplicaListener.class);

    private final EventCodec codec;
    private final InboxGuard inbox;
    private final ListingRefRepository listings;

    public ListingReplicaListener(EventCodec codec, InboxGuard inbox, ListingRefRepository listings) {
        this.codec = codec;
        this.inbox = inbox;
        this.listings = listings;
    }

    @KafkaListener(topics = Topics.LISTING, groupId = "lead-service.listing-ref")
    @Transactional
    public void onListing(String message) {
        EventEnvelope event = codec.read(message);
        if (!EventTypes.LISTING_CHANGED.equals(event.type()) || !inbox.firstDelivery(event.eventId(), CONSUMER)) {
            return;
        }
        ListingSnapshot snapshot = codec.payload(event, ListingSnapshot.class);
        if (snapshot.id() == null || snapshot.ownerId() == null || snapshot.status() == null) {
            // Cannot be applied however often it is retried.
            throw new EventCodec.MalformedEventException("Listing snapshot without id, owner or status", null);
        }
        if (listings.upsert(snapshot) == 0) {
            log.debug("Ignored listing {} v{}: replica already as new", snapshot.id(), snapshot.version());
        }
    }
}
