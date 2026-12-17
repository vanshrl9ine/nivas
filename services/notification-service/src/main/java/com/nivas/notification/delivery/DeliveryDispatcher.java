package com.nivas.notification.delivery;

import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.PromotionEvent;
import com.nivas.contracts.events.Topics;
import com.nivas.messaging.OutboxRecorder;

import com.nivas.notification.NotificationChannel;
import com.nivas.notification.NotificationProperties;
import com.nivas.notification.delivery.RecipientContacts.Contact;
import com.nivas.notification.provider.NotificationProvider;
import com.nivas.notification.provider.OutgoingMessage;
import com.nivas.notification.provider.PermanentDeliveryException;
import com.nivas.notification.template.RenderedMessage;
import com.nivas.notification.template.TemplateRegistry;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Makes one attempt at one delivery: claim, render, send, record.
 *
 * <p>Called right after a request is committed, and again by
 * {@link DeliveryRetryJob} for anything that failed or was interrupted. Never
 * throws: a failure is a state of the delivery, not an error of the caller.
 *
 * <p>Rendering happens per attempt rather than once at intake, so a template
 * wording fix also applies to messages still waiting for a retry.
 */
@Component
public class DeliveryDispatcher {

    private static final Logger log = LoggerFactory.getLogger(DeliveryDispatcher.class);

    /** Long enough for any provider call to finish; short enough that a crash is retried soon. */
    static final Duration CLAIM_LEASE = Duration.ofMinutes(2);

    /** Waits between email attempts, by attempts made so far. */
    static final List<Duration> EMAIL_RETRY = List.of(Duration.ofMinutes(1), Duration.ofMinutes(5),
            Duration.ofMinutes(15), Duration.ofHours(1), Duration.ofHours(2), Duration.ofHours(2));

    static final String DEAD_LETTERED = "notifications_dead_lettered_total";

    private final DeliveryLog deliveries;
    private final RecipientContacts contacts;
    private final TemplateRegistry templates;
    private final Map<NotificationChannel, NotificationProvider> providers = new EnumMap<>(NotificationChannel.class);
    private final NotificationProperties properties;
    private final MeterRegistry meters;
    private OutboxRecorder outbox;
    private TransactionTemplate transactions;

    /** For the alert sponsor's email impression (BE3-11); set by Spring. */
    @Autowired
    void promotionEvents(OutboxRecorder outbox, TransactionTemplate transactions) {
        this.outbox = outbox;
        this.transactions = transactions;
    }

    public DeliveryDispatcher(DeliveryLog deliveries, RecipientContacts contacts, TemplateRegistry templates,
            List<NotificationProvider> providers, NotificationProperties properties, MeterRegistry meters) {
        this.deliveries = deliveries;
        this.contacts = contacts;
        this.templates = templates;
        for (NotificationProvider provider : providers) {
            if (this.providers.putIfAbsent(provider.channel(), provider) != null) {
                throw new IllegalStateException("Two notification providers for " + provider.channel());
            }
        }
        this.properties = properties;
        this.meters = meters;
    }

    public void attempt(UUID deliveryId) {
        Delivery delivery = deliveries.claim(deliveryId, properties.maxAttempts(), CLAIM_LEASE).orElse(null);
        if (delivery == null) {
            return;
        }
        boolean sensitive = TemplateRegistry.isSensitive(delivery.template());
        if (sensitive && delivery.expired(Instant.now())) {
            // Review B3-W1-8: a code or reset link that waited out its lifetime in
            // the retry queue is dropped, never sent late; its parameters go with it.
            deliveries.markFailed(delivery.id(), "Expired before it could be sent", null, true);
            meters.counter("nivas.notification.delivery", "channel", delivery.channel().name(),
                    "outcome", "expired").increment();
            log.info("Delivery {} ({}) expired before it could be sent; dropped", delivery.id(),
                    delivery.template());
            return;
        }
        try {
            NotificationProvider provider = providers.get(delivery.channel());
            if (provider == null) {
                throw new PermanentDeliveryException("No provider for channel " + delivery.channel());
            }
            String address = addressFor(delivery);
            RenderedMessage message = templates.render(delivery.template(), delivery.params(), delivery.channel());
            provider.send(new OutgoingMessage(delivery.id(), delivery.channel(), delivery.template(),
                    delivery.recipientId(), address, message, delivery.params()));

            Optional<PromotionEvent> impression = emailImpression(delivery);
            if (impression.isPresent() && outbox != null) {
                // One commit: the delivery is SENT exactly when its impression is on the outbox.
                transactions.executeWithoutResult(status -> {
                    deliveries.markSent(delivery.id(), sensitive);
                    outbox.record(Topics.PROMOTION, EventTypes.PROMOTION_RECORDED,
                            impression.get().placementId().toString(), 0, impression.get());
                });
            } else {
                deliveries.markSent(delivery.id(), sensitive);
            }
            meters.counter("nivas.notification.delivery", "channel", delivery.channel().name(),
                    "outcome", "sent").increment();

        } catch (PermanentDeliveryException ex) {
            deliveries.markFailed(delivery.id(), ex.getMessage(), null, sensitive);
            meters.counter("nivas.notification.delivery", "channel", delivery.channel().name(),
                    "outcome", "rejected").increment();
            log.warn("Delivery {} ({}) failed permanently: {}", delivery.id(), delivery.template(), ex.getMessage());

        } catch (Exception ex) {
            boolean last = delivery.attempts() >= properties.maxAttempts();
            Duration retryIn = last ? null : retryAfter(delivery);
            if (last) {
                deliveries.markDead(delivery.id(), describe(ex), sensitive);
                meters.counter(DEAD_LETTERED, "channel", delivery.channel().name().toLowerCase(Locale.ROOT))
                        .increment();
            } else {
                deliveries.markFailed(delivery.id(), describe(ex), retryIn, sensitive);
            }
            meters.counter("nivas.notification.delivery", "channel", delivery.channel().name(),
                    "outcome", last ? "gave-up" : "retrying").increment();
            log.warn("Delivery {} ({}) attempt {}/{} failed{}", delivery.id(), delivery.template(),
                    delivery.attempts(), properties.maxAttempts(), last ? "; giving up" : "; will retry in " + retryIn,
                    ex);
        }
    }

    /**
     * §3.11: a successfully sent email that carried an alert sponsor counts one
     * EMAIL impression, de-duplicated by analytics on the delivery id. Nothing
     * for the in-app copy (the web reports that with its token) or a failed send.
     */
    static Optional<PromotionEvent> emailImpression(Delivery delivery) {
        if (delivery.channel() != NotificationChannel.EMAIL || delivery.params() == null) {
            return Optional.empty();
        }
        String placement = delivery.params().get("promotion.placementId");
        String listing = delivery.params().get("promotion.listingId");
        if (placement == null || listing == null) {
            return Optional.empty();
        }
        try {
            String surface = delivery.params().getOrDefault("promotion.surface", "ALERT_EMAIL");
            return Optional.of(new PromotionEvent(UUID.randomUUID(), UUID.fromString(placement), surface,
                    UUID.fromString(listing), "", PromotionEvent.Type.IMPRESSION, PromotionEvent.Channel.EMAIL,
                    Instant.now(), delivery.id().toString()));
        } catch (IllegalArgumentException ex) {
            log.warn("Delivery {} has a malformed promotion; no impression recorded", delivery.id());
            return Optional.empty();
        }
    }

    /**
     * Email follows tech-design A5.1 (1 m, 5 m, 15 m, 1 h, 2 h, 2 h); other
     * channels the configured doubling backoff.
     */
    Duration retryAfter(Delivery delivery) {
        if (delivery.channel() == NotificationChannel.EMAIL) {
            int index = Math.max(0, Math.min(delivery.attempts() - 1, EMAIL_RETRY.size() - 1));
            return EMAIL_RETRY.get(index);
        }
        return properties.backoffAfter(delivery.attempts());
    }

    /**
     * The explicit address when the request carried one (an OTP to a number not
     * yet on any account), else the recipient's from the contacts replica: the
     * phone for SMS and WhatsApp, the email for EMAIL.
     */
    private String addressFor(Delivery delivery) {
        if (delivery.address() != null && !delivery.address().isBlank()) {
            return delivery.address();
        }
        boolean phone = delivery.channel() == NotificationChannel.SMS
                || delivery.channel() == NotificationChannel.WHATSAPP;
        if (!phone && delivery.channel() != NotificationChannel.EMAIL) {
            return null;
        }
        if (delivery.recipientId() == null) {
            throw new PermanentDeliveryException("Neither an address nor a recipient to send to");
        }
        Contact contact = contacts.find(delivery.recipientId())
                // Retryable: the user's record may simply not have replicated yet.
                .orElseThrow(() -> new IllegalStateException(
                        "No contact details yet for recipient " + delivery.recipientId()));
        if (!contact.enabled()) {
            throw new PermanentDeliveryException("Recipient account is disabled");
        }
        String address = phone ? contact.phone() : contact.email();
        if (address == null || address.isBlank()) {
            throw new PermanentDeliveryException("Recipient has no " + delivery.channel() + " address");
        }
        return address;
    }

    private static String describe(Exception ex) {
        String message = ex.getClass().getSimpleName() + ": " + ex.getMessage();
        return message.length() > 1000 ? message.substring(0, 1000) : message;
    }
}
