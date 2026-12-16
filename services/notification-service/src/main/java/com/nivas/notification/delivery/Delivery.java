package com.nivas.notification.delivery;

import java.util.Map;
import java.util.UUID;

import com.nivas.notification.NotificationChannel;

/** A delivery as claimed for one attempt; {@code attempts} already counts this one. */
public record Delivery(
        UUID id,
        String dedupeKey,
        String template,
        NotificationChannel channel,
        UUID recipientId,
        String address,
        Map<String, String> params,
        int attempts) {
}
