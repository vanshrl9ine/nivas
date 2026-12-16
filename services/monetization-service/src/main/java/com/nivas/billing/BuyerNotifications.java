package com.nivas.billing;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.NotificationRequested;
import com.nivas.contracts.events.Topics;
import com.nivas.messaging.OutboxRecorder;

/**
 * Requests a billing notification on each channel the §3.17 catalogue lists
 * for it: EMAIL and IN_APP for every {@code billing.*} template. One command
 * per channel, since notification-service delivers exactly the channel it is
 * asked for (review B2-W2-5). IN_APP keeps the dedupe key it always had, so a
 * request replayed across this change is not shown twice; EMAIL adds
 * {@code :email}, since a key is unique across all channels.
 */
public final class BuyerNotifications {

    static final List<String> CHANNELS = List.of("IN_APP", "EMAIL");

    private BuyerNotifications() {
    }

    /** Records the commands in the caller's transaction, through the outbox. */
    public static void request(OutboxRecorder outbox, String dedupeKey, String template, UUID userId,
            Map<String, String> params) {
        for (String channel : CHANNELS) {
            String key = "IN_APP".equals(channel) ? dedupeKey : dedupeKey + ":email";
            outbox.record(Topics.NOTIFICATION, EventTypes.NOTIFICATION_REQUESTED, userId.toString(), 0,
                    new NotificationRequested(key, template, userId, null, channel, params));
        }
    }
}
