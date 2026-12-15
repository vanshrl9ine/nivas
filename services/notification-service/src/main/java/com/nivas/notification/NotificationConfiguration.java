package com.nivas.notification;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Turns on scheduling for {@link com.nivas.notification.delivery.DeliveryRetryJob}.
 * nivas-messaging's outbox configuration enables it too, but only as a side
 * effect; the retry job is this service's own, so it does not depend on that.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
class NotificationConfiguration {
}
