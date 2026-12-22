package com.nivas.seller;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.contracts.events.EntitlementChanged;
import com.nivas.contracts.events.EventEnvelope;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.events.UserChanged;
import com.nivas.messaging.EventCodec;
import com.nivas.messaging.InboxGuard;

/**
 * Keeps the seller replicas in step with the services that own them.
 *
 * <p>Each handler is one transaction: inbox row, replica write, commit. A
 * redelivered event finds its inbox row and does nothing; an exception rolls
 * both back and the error handler retries, then dead-letters.
 */
@Component
public class ReplicaListeners {

    private static final Logger log = LoggerFactory.getLogger(ReplicaListeners.class);

    private final EventCodec codec;
    private final InboxGuard inbox;
    private final SellerProfileRepository profiles;
    private final SellerEntitlementRepository entitlements;
    private final com.nivas.catalog.PropertyService listings;

    public ReplicaListeners(EventCodec codec, InboxGuard inbox, SellerProfileRepository profiles,
            SellerEntitlementRepository entitlements, com.nivas.catalog.PropertyService listings) {
        this.codec = codec;
        this.inbox = inbox;
        this.profiles = profiles;
        this.entitlements = entitlements;
        this.listings = listings;
    }

    @KafkaListener(topics = Topics.USER, groupId = "listing-service.sellers")
    @Transactional
    public void onUser(String message) {
        EventEnvelope event = codec.read(message);
        if (!inbox.firstDelivery(event.eventId(), "seller-profiles")) {
            return;
        }
        UserChanged user = codec.payload(event, UserChanged.class);
        SellerProfile profile = profiles.findById(user.userId()).orElseGet(() -> new SellerProfile(user.userId()));
        if (profile.apply(user.fullName(), user.phone(), user.role().name(), event.aggregateVersion(),
                user.phoneVerified(), user.agencyName(), user.agentReraNumber(), user.agentReraState(),
                user.enabled())) {
            profiles.save(profile);
            if (!user.enabled()) {
                // Deactivated or deleted (B1-W2-3): nothing of theirs stays public.
                int archived = listings.archiveAllOf(user.userId());
                log.info("Seller {} was disabled; archived {} listing(s)", user.userId(), archived);
            }
        }
    }

    @KafkaListener(topics = Topics.BILLING, groupId = "listing-service.entitlements")
    @Transactional
    public void onBilling(String message) {
        EventEnvelope event = codec.read(message);
        if (!EventTypes.ENTITLEMENT_CHANGED.equals(event.type())
                || !inbox.firstDelivery(event.eventId(), "seller-entitlements")) {
            return;
        }
        EntitlementChanged change = codec.payload(event, EntitlementChanged.class);
        UUID userId = change.userId();
        SellerEntitlement entitlement = entitlements.findById(userId).orElseGet(() -> new SellerEntitlement(userId));
        if (entitlement.apply(change.packageCode(), change.listingLimit(), change.autoVerify(),
                change.validUntil(), event.occurredAt(), event.aggregateVersion())) {
            entitlements.save(entitlement);
            log.info("Seller {} is now on {} ({} listings)", userId, change.packageCode(), change.listingLimit());
        }
    }
}
