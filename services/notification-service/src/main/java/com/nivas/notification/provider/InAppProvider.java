package com.nivas.notification.provider;

import org.springframework.stereotype.Component;

import com.nivas.notification.NotificationChannel;
import com.nivas.notification.inbox.InAppInbox;

/**
 * "Sending" in-app means putting the message in the recipient's inbox.
 *
 * <p>Goes through the same delivery pipeline as every other channel so that it
 * gets the same de-duplication, log and retries. The insert is idempotent per
 * delivery, so a retry after a half-finished attempt cannot add a second item.
 */
@Component
public class InAppProvider implements NotificationProvider {

    private final InAppInbox inbox;

    public InAppProvider(InAppInbox inbox) {
        this.inbox = inbox;
    }

    @Override
    public NotificationChannel channel() {
        return NotificationChannel.IN_APP;
    }

    @Override
    public void send(OutgoingMessage out) {
        if (out.recipientId() == null) {
            throw new PermanentDeliveryException("An in-app notification needs a recipient id");
        }
        inbox.store(out.deliveryId(), out.recipientId(), out.template(), out.message());
    }
}
