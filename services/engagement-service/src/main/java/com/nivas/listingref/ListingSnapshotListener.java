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
import com.nivas.savedsearch.InstantAlertService;
import com.nivas.shortlist.pricewatch.PriceDropAlerts;

/**
 * Keeps {@code listing_ref} in step with listing-service, and fires instant
 * alerts when a listing goes live.
 *
 * <p>One transaction per record: inbox row, replica write, any notification
 * requests, commit. A redelivered snapshot finds its inbox row and does nothing;
 * an exception rolls all of it back and the platform error handler retries,
 * then dead-letters.
 */
@Component
public class ListingSnapshotListener {

    private final EventCodec codec;
    private final InboxGuard inbox;
    private final ListingReplica replica;
    private final InstantAlertService instantAlerts;
    private final PriceDropAlerts priceDrops;

    public ListingSnapshotListener(EventCodec codec, InboxGuard inbox, ListingReplica replica,
            InstantAlertService instantAlerts, PriceDropAlerts priceDrops) {
        this.codec = codec;
        this.inbox = inbox;
        this.replica = replica;
        this.instantAlerts = instantAlerts;
        this.priceDrops = priceDrops;
    }

    @KafkaListener(topics = Topics.LISTING, groupId = "engagement-service.listing-ref")
    @Transactional
    public void onListing(String message) {
        EventEnvelope event = codec.read(message);
        if (!EventTypes.LISTING_CHANGED.equals(event.type())
                || !inbox.firstDelivery(event.eventId(), "listing-ref")) {
            return;
        }
        ListingSnapshot snapshot = codec.payload(event, ListingSnapshot.class);
        ListingReplica.Applied applied = replica.apply(snapshot);
        if (applied.becameActive()) {
            instantAlerts.onListingWentLive(applied.listing());
        }
        if (applied.changed()) {
            // BE3-19: people who shortlisted it hear of a price drop.
            priceDrops.onPriceChange(applied.listing(), applied.previousPrice());
        }
    }
}
