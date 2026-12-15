package com.nivas.notification.provider;

import java.util.Map;
import java.util.UUID;

import com.nivas.notification.NotificationChannel;
import com.nivas.notification.template.RenderedMessage;

/**
 * Everything a provider needs for one attempt.
 *
 * @param address resolved email or phone; null for IN_APP and PUSH
 * @param params  the raw parameters, so providers can mask secrets in logs
 */
public record OutgoingMessage(
        UUID deliveryId,
        NotificationChannel channel,
        String template,
        UUID recipientId,
        String address,
        RenderedMessage message,
        Map<String, String> params) {
}
