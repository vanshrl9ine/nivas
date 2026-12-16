package com.nivas.billing.lifecycle;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.nivas.billing.OrderService;
import com.nivas.billing.domain.OrderStatus;

/**
 * Every {@code nivas.payments.reconcile-interval} (5 min), asks the provider
 * about each PENDING order older than {@code reconcile-after} (2 min), so a
 * webhook that never arrived still fulfils (tech-design §A5.3), and about
 * each order that closed unpaid in the last 24 hours (at most hourly), so a
 * capture on it is refunded (B2-W2-2). One
 * transaction per order; a provider that cannot be reached leaves the order
 * as it was for the next run.
 */
@Component
public class ReconciliationJob {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationJob.class);

    static final int BATCH_SIZE = 100;

    private final OrderService orders;
    private final boolean scheduled;

    /** @param scheduled {@code nivas.billing.expiry-enabled}; off, only an explicit run does anything */
    public ReconciliationJob(OrderService orders, @Value("${nivas.billing.expiry-enabled:true}") boolean scheduled) {
        this.orders = orders;
        this.scheduled = scheduled;
    }

    @Scheduled(fixedDelayString = "${nivas.payments.reconcile-interval:PT5M}", initialDelayString = "PT40S")
    public void scheduled() {
        if (scheduled) {
            run();
        }
    }

    /** @return how many orders this call found paid */
    public int run() {
        int paid = 0;
        for (UUID id : orders.dueForReconciliation(BATCH_SIZE)) {
            try {
                if (orders.reconcile(id) != OrderStatus.PENDING) {
                    paid++;
                }
            } catch (RuntimeException e) {
                log.warn("Could not reconcile order {}: {}", id, e.toString());
            }
        }
        if (paid > 0) {
            log.info("Reconciliation settled {} order(s) whose webhook had not arrived", paid);
        }
        // Closed, unpaid orders: a capture whose webhook was lost goes to the
        // late-capture refund instead of staying captured (B2-W2-2).
        int late = 0;
        for (UUID id : orders.dueForLateCaptureCheck(BATCH_SIZE)) {
            try {
                OrderStatus now = orders.reconcile(id);
                if (now == OrderStatus.REFUND_DUE || now == OrderStatus.REFUNDED) {
                    late++;
                }
            } catch (RuntimeException e) {
                log.warn("Could not check closed order {} for a late capture: {}", id, e.toString());
            }
        }
        if (late > 0) {
            log.warn("Reconciliation found {} late capture(s) on closed orders; refunding", late);
        }
        return paid + late;
    }
}
