package com.nivas.notification;

import java.util.Locale;
import java.util.UUID;

/** How a message reaches someone. One provider per channel. */
public enum NotificationChannel {
    SMS,
    EMAIL,
    PUSH,
    IN_APP,
    /** Approved template messages, only to people who opted in (BE3-20, off by default). */
    WHATSAPP;

    /**
     * The channel to use for a request: the producer's choice when it named a
     * known one, otherwise inferred from what the request can be delivered to.
     *
     * <p>An unknown name falls back to inference rather than failing: a producer
     * on a newer contract naming a channel this service does not have yet should
     * still get its message delivered somehow.
     *
     * @return null when nothing about the request is deliverable
     */
    public static NotificationChannel resolve(String requested, String address, UUID recipientId) {
        if (requested != null && !requested.isBlank()) {
            try {
                return valueOf(requested.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                // fall through to inference
            }
        }
        if (address != null && !address.isBlank()) {
            return address.contains("@") ? EMAIL : SMS;
        }
        return recipientId != null ? IN_APP : null;
    }
}
