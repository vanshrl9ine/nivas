package com.nivas.billing.lifecycle;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.nivas.billing.OrderService;

/**
 * Expires orders left unpaid past their {@code expiresAt}
 * ({@code NIVAS_ORDER_PENDING_TTL}, T-11), one transaction each so one bad row
 * cannot hold up the rest. Each is first checked with the provider: a payment
 * whose webhook is merely late is fulfilled, not refunded. Also run by
 * {@code POST /api/v1/admin/billing/jobs/order-expiry/run} outside production.
 */
@Component
public class OrderExpiryJob {

    private static final Logger log = LoggerFactory.getLogger(OrderExpiryJob.class);

    static final int BATCH_SIZE = 200;

    private final OrderService orders;
    private final boolean scheduled;

    /** @param scheduled {@code nivas.billing.expiry-enabled}; off, only an explicit run does anything */
    public OrderExpiryJob(OrderService orders, @Value("${nivas.billing.expiry-enabled:true}") boolean scheduled) {
        this.orders = orders;
        this.scheduled = scheduled;
    }

    @Scheduled(fixedDelayString = "${nivas.payments.order-expiry-interval:PT1M}", initialDelayString = "PT20S")
    public void scheduled() {
        if (scheduled) {
            run();
        }
    }

    /** @return how many orders this call expired */
    public int run() {
        int expired = 0;
        for (UUID id : orders.dueForExpiry(BATCH_SIZE)) {
            try {
                if (orders.expire(id)) {
                    expired++;
                }
            } catch (RuntimeException e) {
                log.warn("Could not expire order {}: {}", id, e.toString());
            }
        }
        if (expired > 0) {
            log.info("Expired {} unpaid order(s)", expired);
        }
        return expired;
    }
}
