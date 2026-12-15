package com.nivas.indexing;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.nivas.contracts.events.EventEnvelope;
import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.events.Topics;
import com.nivas.messaging.EventCodec;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * Projects listing snapshots into Elasticsearch.
 *
 * <p>The monolith's indexer received a thin "listing X changed" event and read
 * the listing back from Postgres. Across a service boundary that read becomes a
 * synchronous call per event, coupling search's availability to listing's. The
 * event now carries the whole listing instead, so this is a pure projection.
 *
 * <p>Safe under redelivery and reordering without an inbox table: each write
 * carries the listing's version, and Elasticsearch's external versioning drops
 * anything older than what it holds. Failures propagate, so the shared error
 * handler retries with backoff and then parks the record on the dead-letter
 * topic instead of wedging the partition; a malformed payload goes straight
 * there.
 */
@Component
public class ListingIndexer {

    private final PropertyIndexService indexService;
    private final EventCodec codec;
    private final Counter processed;
    private final Timer projection;

    public ListingIndexer(PropertyIndexService indexService, EventCodec codec, MeterRegistry meters) {
        this.indexService = indexService;
        this.codec = codec;
        this.processed = Counter.builder("nivas.indexer.processed")
                .description("Listing snapshots projected into Elasticsearch").register(meters);
        this.projection = Timer.builder("nivas.indexer.projection")
                .description("Time to project one snapshot").register(meters);
    }

    @KafkaListener(topics = Topics.LISTING, groupId = "search-service.indexer")
    public void onListing(String message) {
        EventEnvelope event = codec.read(message);
        ListingSnapshot snapshot = codec.payload(event, ListingSnapshot.class);
        projection.record(() -> indexService.apply(snapshot));
        processed.increment();
    }
}
