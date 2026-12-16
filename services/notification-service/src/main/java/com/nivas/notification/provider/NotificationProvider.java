package com.nivas.notification.provider;

import com.nivas.notification.NotificationChannel;

/**
 * Sends one message on one channel.
 *
 * <p>Implementations throw on failure; the dispatcher records the error and
 * schedules a retry. Throw {@link PermanentDeliveryException} for failures no
 * retry can fix (an invalid number), so they stop costing attempts.
 *
 * <p>Must be safe to call twice for the same delivery: a crash between a
 * provider accepting the message and the log recording it leads to a retry.
 * Real vendors take an idempotency key for this; pass the delivery id.
 */
public interface NotificationProvider {

    NotificationChannel channel();

    void send(OutgoingMessage message) throws Exception;
}
