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
        int attempts,
        // When the request was recorded: a code's lifetime runs from here (review B3-W1-8).
        java.time.Instant createdAt) {

    public Delivery(UUID id, String dedupeKey, String template, NotificationChannel channel, UUID recipientId,
            String address, Map<String, String> params, int attempts) {
        this(id, dedupeKey, template, channel, recipientId, address, params, attempts, null);
    }

    /**
     * Whether a message carrying a code or reset link ({@code expiresInMinutes})
     * has outlived it: sending a dead code only confuses the person who gets it.
     */
    public boolean expired(java.time.Instant now) {
        if (createdAt == null || params == null) {
            return false;
        }
        String minutes = params.get("expiresInMinutes");
        if (minutes == null) {
            return false;
        }
        try {
            return createdAt.plus(java.time.Duration.ofMinutes(Long.parseLong(minutes.strip()))).isBefore(now);
        } catch (NumberFormatException ex) {
            return false;
        }
    }
}
