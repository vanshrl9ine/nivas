package com.nivas.billing.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.EnumSet;

import org.junit.jupiter.api.Test;

/** The order lifecycle of §3.14 / tech-design §A5.3 (BE2-19). */
class OrderStatusTest {

    @Test
    void aPendingOrderCanEndEveryWayButStayPending() {
        for (OrderStatus target : OrderStatus.values()) {
            assertThat(OrderStatus.PENDING.canTransitionTo(target)).as("PENDING -> %s", target)
                    .isEqualTo(target != OrderStatus.PENDING);
        }
    }

    @Test
    void anExpiredOrCancelledOrderCanOnlyComeToOweARefund() {
        for (OrderStatus from : EnumSet.of(OrderStatus.EXPIRED, OrderStatus.CANCELLED)) {
            for (OrderStatus target : OrderStatus.values()) {
                assertThat(from.canTransitionTo(target)).as("%s -> %s", from, target)
                        .isEqualTo(target == OrderStatus.REFUND_DUE);
            }
        }
    }

    @Test
    void paidIsEnteredOnlyFromPendingOrFailed() {
        assertThat(EnumSet.allOf(OrderStatus.class).stream().filter(s -> s.canTransitionTo(OrderStatus.PAID)))
                .containsExactlyInAnyOrder(OrderStatus.PENDING, OrderStatus.FAILED);
        assertThat(OrderStatus.REFUNDED.canTransitionTo(OrderStatus.REFUND_DUE)).isFalse();
    }

    @Test
    void aFailedOrderIsPaidOrClosedByExpiryOrARetry() {
        for (OrderStatus target : OrderStatus.values()) {
            assertThat(OrderStatus.FAILED.canTransitionTo(target)).as("FAILED -> %s", target)
                    .isEqualTo(EnumSet.of(OrderStatus.PAID, OrderStatus.EXPIRED, OrderStatus.CANCELLED)
                            .contains(target));
        }
    }

    @Test
    void onlyFailedExpiredAndCancelledOrdersAreRetried() {
        assertThat(EnumSet.allOf(OrderStatus.class).stream().filter(OrderStatus::isRetryable))
                .containsExactlyInAnyOrder(OrderStatus.FAILED, OrderStatus.EXPIRED, OrderStatus.CANCELLED);
    }
}
