package com.nivas.notification.delivery;

import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.nivas.notification.NotificationProperties;

/**
 * Retries deliveries that failed, and finishes ones whose first attempt was
 * interrupted (the process died between committing the request and sending).
 *
 * <p>Safe to run on every pod at once: each delivery is claimed by a
 * conditional UPDATE, so a delivery listed by two pods is attempted by one.
 */
@Component
public class DeliveryRetryJob {

    private static final Logger log = LoggerFactory.getLogger(DeliveryRetryJob.class);

    private final DeliveryLog deliveries;
    private final DeliveryDispatcher dispatcher;
    private final NotificationProperties properties;

    public DeliveryRetryJob(DeliveryLog deliveries, DeliveryDispatcher dispatcher, NotificationProperties properties) {
        this.deliveries = deliveries;
        this.dispatcher = dispatcher;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${nivas.notification.retry-interval:PT15S}",
            initialDelayString = "${nivas.notification.retry-interval:PT15S}")
    public void retryDue() {
        List<UUID> due = deliveries.due(properties.maxAttempts(), properties.retryBatchSize());
        if (!due.isEmpty()) {
            log.debug("Retrying {} notification deliveries", due.size());
        }
        due.forEach(dispatcher::attempt);
    }
}
