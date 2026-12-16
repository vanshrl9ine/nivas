package com.nivas.billing.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;

import org.junit.jupiter.api.Test;

/** A retry closes the order it retries (review B2-W2-1). */
class PaymentOrderSupersedeTest {

    @Test
    void aFailedOrderIsCancelledAsRetriedAndOthersAreLeftAlone() throws Exception {
        PaymentOrder failed = withStatus(OrderStatus.FAILED);
        assertThat(failed.supersede()).isTrue();
        assertThat(failed.getStatus()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(failed.getFailureReason()).isEqualTo("retried");
        assertThat(failed.supersede()).isFalse();

        for (OrderStatus closed : new OrderStatus[] { OrderStatus.EXPIRED, OrderStatus.CANCELLED }) {
            PaymentOrder order = withStatus(closed);
            assertThat(order.supersede()).isFalse();
            assertThat(order.getStatus()).isEqualTo(closed);
        }
    }

    @Test
    void aFailedOrderExpiresLikeAPendingOne() throws Exception {
        assertThat(withStatus(OrderStatus.FAILED).expire()).isTrue();
        assertThat(withStatus(OrderStatus.PENDING).expire()).isTrue();
        assertThat(withStatus(OrderStatus.PAID).expire()).isFalse();
    }

    private static PaymentOrder withStatus(OrderStatus status) throws Exception {
        var constructor = PaymentOrder.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        PaymentOrder order = constructor.newInstance();
        Field field = PaymentOrder.class.getDeclaredField("status");
        field.setAccessible(true);
        field.set(order, status);
        return order;
    }
}
