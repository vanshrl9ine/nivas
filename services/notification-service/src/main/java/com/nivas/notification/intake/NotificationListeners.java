package com.nivas.notification.intake;

import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.nivas.contracts.events.EventEnvelope;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.NotificationRequested;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.events.UserChanged;
import com.nivas.messaging.EventCodec;
import com.nivas.messaging.InboxGuard;
import com.nivas.notification.NotificationChannel;
import com.nivas.notification.delivery.DeletedRecipients;
import com.nivas.notification.delivery.DeliveryDispatcher;
import com.nivas.notification.delivery.DeliveryLog;
import com.nivas.notification.delivery.RecipientContacts;
import com.nivas.notification.preferences.NotificationPreferences;
import com.nivas.notification.template.TemplateRegistry;
import com.nivas.notification.whatsapp.WhatsAppSender;

/**
 * Turns {@code notification.requested} commands into deliveries.
 *
 * <p>This service deliberately does <em>not</em> consume {@code nivas.lead.v1}
 * or {@code nivas.billing.v1} to decide on its own when to notify. Those are
 * facts about other domains; deciding that a status change deserves a message,
 * to whom, and under which dedupe key is domain logic that belongs with the
 * producer (lead-service knows a lead was created for an owner who wants
 * email; notification-service would have to re-derive it from every field of
 * every event and track each domain's lifecycle). Explicit commands also give
 * every message a producer-chosen dedupe key, which is what makes "exactly one
 * receipt per order" hold across retries. The ADR lists those topics as
 * consumed; this is the narrower choice, and lead- and monetization-service
 * are expected to send {@code lead.new} and {@code billing.receipt} commands.
 *
 * <p>It does consume {@code nivas.user.v1}, only to keep contact details for
 * recipients addressed by id, and to delete a deleted account's messages.
 */
@Component
public class NotificationListeners {

    private static final Logger log = LoggerFactory.getLogger(NotificationListeners.class);

    private final EventCodec codec;
    private final InboxGuard inbox;
    private final DeliveryLog deliveries;
    private final DeliveryDispatcher dispatcher;
    private final RecipientContacts contacts;
    private final NotificationPreferences preferences;
    private final WhatsAppSender whatsApp;
    private final DeletedRecipients deletedRecipients;

    public NotificationListeners(EventCodec codec, InboxGuard inbox, DeliveryLog deliveries,
            DeliveryDispatcher dispatcher, RecipientContacts contacts, NotificationPreferences preferences,
            WhatsAppSender whatsApp, DeletedRecipients deletedRecipients) {
        this.deletedRecipients = deletedRecipients;
        this.preferences = preferences;
        this.whatsApp = whatsApp;
        this.codec = codec;
        this.inbox = inbox;
        this.deliveries = deliveries;
        this.dispatcher = dispatcher;
        this.contacts = contacts;
    }

    @KafkaListener(topics = Topics.NOTIFICATION, groupId = "notification-service.requests")
    @Transactional
    public void onRequest(String message) {
        EventEnvelope event = codec.read(message);
        if (!EventTypes.NOTIFICATION_REQUESTED.equals(event.type())
                || !inbox.firstDelivery(event.eventId(), "notification-requests")) {
            return;
        }
        NotificationRequested request = codec.payload(event, NotificationRequested.class);

        NotificationChannel channel = NotificationChannel.resolve(request.channel(), request.address(),
                request.recipientId());
        if (channel == null) {
            // Nothing to deliver to and nothing a retry could change; dead-lettering
            // would only park it. Logged so the producer's bug is visible.
            log.warn("Dropped notification {} ({}): no recipient, address or channel", event.eventId(),
                    request.template());
            return;
        }

        if (request.recipientId() != null && deletedRecipients.contains(request.recipientId())) {
            log.debug("Dropped notification {} ({}): the recipient deleted their account", event.eventId(),
                    request.template());
            return;
        }

        // The producer's key is the real de-duplication key. The event id is only
        // a fallback for producers that forgot one: it stops Kafka redelivery but
        // not a producer-side retry, which mints a new event.
        String dedupeKey = request.dedupeKey() != null && !request.dedupeKey().isBlank()
                ? request.dedupeKey()
                : "event:" + event.eventId();
        String template = request.template() == null ? "unknown" : request.template();

        // BE3-17: the recipient's preferences for this template's category and channel.
        // BE3-20: WhatsApp also only while it is switched on with an approved template.
        boolean wanted = preferences.allows(request.recipientId(), TemplateRegistry.category(template), channel);
        if (!wanted || channel == NotificationChannel.WHATSAPP && !whatsApp.canSend(template)) {
            deliveries.enqueueSkipped(dedupeKey, template, channel, request.recipientId(), event.eventId());
            log.debug("Notification {} ({}) on {} skipped: {}", dedupeKey, template, channel,
                    wanted ? "the channel is off" : "turned off by the recipient");
            return;
        }
        Optional<UUID> created = deliveries.enqueue(dedupeKey, template, channel, request.recipientId(),
                request.address(), request.params(), event.eventId());
        if (created.isEmpty()) {
            log.debug("Duplicate notification {} ignored", dedupeKey);
            return;
        }

        // Send only once the delivery row is committed, so a message is never
        // out without a log entry. If the process dies before this runs, the
        // retry job finds the QUEUED row and sends it.
        UUID deliveryId = created.get();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                dispatcher.attempt(deliveryId);
            }
        });
    }

    @KafkaListener(topics = Topics.USER, groupId = "notification-service.contacts")
    @Transactional
    public void onUser(String message) {
        EventEnvelope event = codec.read(message);
        if (!inbox.firstDelivery(event.eventId(), "recipient-contacts")) {
            return;
        }
        UserChanged user = codec.payload(event, UserChanged.class);
        contacts.apply(user, event.aggregateVersion());
        if (user.deleted()) {
            deletedRecipients.erase(user.userId());
        }
    }
}
