package com.nivas.analytics.ingest;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.analytics.AnalyticsProperties;
import com.nivas.analytics.promotion.PromotionService;
import com.nivas.contracts.events.EventEnvelope;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.LeadEvent;
import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.events.ListingViewed;
import com.nivas.contracts.events.PromotionEvent;
import com.nivas.contracts.events.Topics;
import com.nivas.messaging.EventCodec;
import com.nivas.messaging.InboxGuard;

/**
 * Builds the analytics read model from the topics it depends on.
 *
 * <p>This is the only way data enters this service. Dashboards never call
 * listing-service or lead-service, so a seller can read their numbers while
 * either is down, and a dashboard query can never slow a transactional database.
 *
 * <p>Each handler is one transaction: inbox row first, then the write. The
 * counters are the reason the inbox matters here: Kafka delivers at least once,
 * and without it a redelivered view would be a second view.
 *
 * <p>Separate consumer groups per topic, so a backlog of views (the busiest
 * topic by far) never delays a listing snapshot.
 */
@Component
public class AnalyticsEventListeners {

    private static final Logger log = LoggerFactory.getLogger(AnalyticsEventListeners.class);

    private final EventCodec codec;
    private final InboxGuard inbox;
    private final FactsWriter facts;
    private final AnalyticsProperties properties;
    private final PromotionService promotions;

    public AnalyticsEventListeners(EventCodec codec, InboxGuard inbox, FactsWriter facts,
            AnalyticsProperties properties, PromotionService promotions) {
        this.codec = codec;
        this.inbox = inbox;
        this.facts = facts;
        this.properties = properties;
        this.promotions = promotions;
    }

    @KafkaListener(topics = Topics.LISTING, groupId = "analytics-service.listings")
    @Transactional
    public void onListing(String message) {
        EventEnvelope event = codec.read(message);
        if (!EventTypes.LISTING_CHANGED.equals(event.type())
                || !inbox.firstDelivery(event.eventId(), "listing-facts")) {
            return;
        }
        ListingSnapshot snapshot = codec.payload(event, ListingSnapshot.class);
        if (!facts.applySnapshot(snapshot)) {
            log.debug("Ignored listing {} v{}: already have a newer version", snapshot.id(), snapshot.version());
        }
        // Whether a promoted listing could be served that day (F-08, BE2-16).
        facts.recordStatusDay(snapshot, dayOf(snapshot.updatedAt(), event.occurredAt()));
    }

    /** EMAIL impressions and clicks from notification-service; each counted once by its dedupeKey (BE2-16). */
    @KafkaListener(topics = Topics.PROMOTION, groupId = "analytics-service.promotions")
    @Transactional
    public void onPromotion(String message) {
        EventEnvelope event = codec.read(message);
        if (!EventTypes.PROMOTION_RECORDED.equals(event.type())) {
            return;
        }
        promotions.recordEvent(codec.payload(event, PromotionEvent.class));
    }

    @KafkaListener(topics = Topics.LISTING_VIEWS, groupId = "analytics-service.views")
    @Transactional
    public void onView(String message) {
        EventEnvelope event = codec.read(message);
        if (!EventTypes.LISTING_VIEWED.equals(event.type())
                || !inbox.firstDelivery(event.eventId(), "listing-views-daily")) {
            return;
        }
        ListingViewed view = codec.payload(event, ListingViewed.class);
        UUID owner = view.ownerId() != null ? view.ownerId() : facts.ownerOf(view.listingId());
        if (owner == null) {
            // Without an owner the view can never appear on anyone's dashboard.
            // Losing one view is harmless (the producer already treats views as
            // best-effort); dead-lettering it would only be noise.
            log.warn("Dropped a view of {}: no owner in the event and no snapshot yet", view.listingId());
            return;
        }
        facts.countView(view.listingId(), owner, dayOf(view.viewedAt(), event.occurredAt()));
    }

    @KafkaListener(topics = Topics.LEAD, groupId = "analytics-service.leads")
    @Transactional
    public void onLead(String message) {
        EventEnvelope event = codec.read(message);
        boolean leadEvent = EventTypes.LEAD_CREATED.equals(event.type())
                || EventTypes.LEAD_UPDATED.equals(event.type());
        if (!leadEvent || !inbox.firstDelivery(event.eventId(), "lead-facts")) {
            return;
        }
        LeadEvent lead = codec.payload(event, LeadEvent.class);
        Instant occurredAt = event.occurredAt() != null ? event.occurredAt() : Instant.now();
        facts.applyLead(lead, occurredAt, dayOf(lead.createdAt(), occurredAt));
        // A lead from a promoted card's click counts for that placement (DEC-31).
        if (EventTypes.LEAD_CREATED.equals(event.type()) && lead.promotionToken() != null) {
            promotions.attributeLead(lead, lead.createdAt() != null ? lead.createdAt() : occurredAt);
        }
    }

    private LocalDate dayOf(Instant when, Instant fallback) {
        Instant instant = when != null ? when : fallback != null ? fallback : Instant.now();
        return instant.atZone(properties.zone()).toLocalDate();
    }
}
