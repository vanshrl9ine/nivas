package com.nivas.notification.whatsapp;

import org.springframework.stereotype.Component;

import com.nivas.notification.NotificationChannel;
import com.nivas.notification.delivery.DeliveryLog;
import com.nivas.notification.preferences.NotificationPreferences;
import com.nivas.notification.provider.NotificationProvider;
import com.nivas.notification.provider.OutgoingMessage;
import com.nivas.notification.provider.PermanentDeliveryException;
import com.nivas.notification.template.TemplateRegistry;
import com.nivas.notification.whatsapp.WhatsAppSender.WhatsAppRefused;

/**
 * The WHATSAPP channel of the delivery pipeline (tech-design §A5.5): approved
 * template messages, only to people with a stored WhatsApp opt-in.
 *
 * <p>The opt-in is checked at intake and again here, so a retry after the
 * person turned WhatsApp off sends nothing. An API outage or the platform cap
 * is retried on the pipeline's schedule; every other refusal ends the delivery.
 */
@Component
public class WhatsAppCloudProvider implements NotificationProvider {

    private final WhatsAppSender sender;
    private final DeliveryLog deliveries;
    private final NotificationPreferences preferences;

    public WhatsAppCloudProvider(WhatsAppSender sender, DeliveryLog deliveries, NotificationPreferences preferences) {
        this.sender = sender;
        this.deliveries = deliveries;
        this.preferences = preferences;
    }

    @Override
    public NotificationChannel channel() {
        return NotificationChannel.WHATSAPP;
    }

    @Override
    public void send(OutgoingMessage out) {
        if (!preferences.allows(out.recipientId(), TemplateRegistry.category(out.template()),
                NotificationChannel.WHATSAPP)) {
            throw new PermanentDeliveryException("WhatsApp not sent: the recipient has not opted in");
        }
        try {
            String messageId = sender.send(out.deliveryId(), out.template(), out.address(), out.params());
            deliveries.recordProviderAccepted(out.deliveryId(), messageId, "accepted");
        } catch (WhatsAppRefused refused) {
            switch (refused.reason()) {
                case PROVIDER_FAILED, PLATFORM_CAP -> throw new IllegalStateException(
                        "WhatsApp not sent (" + refused.reason() + ")");
                default -> throw new PermanentDeliveryException("WhatsApp not sent (" + refused.reason() + ")");
            }
        }
    }
}
