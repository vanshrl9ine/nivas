package com.nivas.billing.lifecycle;

import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.nivas.billing.BillingService;
import com.nivas.billing.OrderService;
import com.nivas.placement.PlacementService;

/**
 * Retires what has run out: lapsed subscriptions and finished placements;
 * asks again for refunds still owed; and sends the billing notices that are
 * due ({@link BillingNoticeJob}, BE2-22). Unpaid orders are
 * {@link OrderExpiryJob}'s.
 *
 * <p>Subscriptions are expired one per transaction through
 * {@link BillingService#expireIfLapsed}, which re-checks under the row's
 * optimistic lock and records {@code billing.entitlement-changed} with the
 * expiry. A renewal landing between the scan and the update therefore wins, a
 * bad row cannot block the rest, and running on several replicas at once costs
 * only a wasted read.
 *
 * <p>Without this listing-service would still fall back to the free tier on its
 * own once {@code validUntil} passes, but the user's ACTIVE row here would sit
 * there blocking the partial unique index until they next touched billing.
 */
@Component
@ConditionalOnProperty(prefix = "nivas.billing", name = "expiry-enabled", matchIfMissing = true)
public class BillingExpiryJob {

    private static final Logger log = LoggerFactory.getLogger(BillingExpiryJob.class);

    static final int BATCH_SIZE = 200;

    private final BillingService billing;
    private final OrderService orders;
    private final PlacementService placements;
    private final BillingNoticeJob notices;

    public BillingExpiryJob(BillingService billing, OrderService orders, PlacementService placements,
            BillingNoticeJob notices) {
        this.billing = billing;
        this.orders = orders;
        this.placements = placements;
        this.notices = notices;
    }

    @Scheduled(fixedDelayString = "${nivas.billing.subscription-expiry-interval:PT5M}", initialDelayString = "PT30S")
    public void run() {
        expireSubscriptions();
        try {
            placements.expireFinished();
            // Unpaid orders are expired by OrderExpiryJob (BE2-19).
            orders.retryRefunds();
        } catch (RuntimeException e) {
            log.warn("Placement/order sweep failed; will retry next tick: {}", e.toString());
        }
        // After the sweep, so a boost that just expired is announced on this tick (BE2-22).
        notices.run();
    }

    /** @return how many subscriptions this call expired; visible for tests */
    public int expireSubscriptions() {
        List<UUID> due = billing.lapsedSubscriptionIds(BATCH_SIZE);
        int expired = 0;
        for (UUID id : due) {
            try {
                if (billing.expireIfLapsed(id)) {
                    expired++;
                }
            } catch (RuntimeException e) {
                log.warn("Could not expire subscription {}: {}", id, e.toString());
            }
        }
        if (expired > 0) {
            log.info("Expired {} lapsed subscription(s)", expired);
        }
        return expired;
    }
}
