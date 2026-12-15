package com.nivas.billing.domain;

/** Where a payment attempt got to. */
public enum OrderStatus {

    /** Created locally and at the gateway; the buyer has not paid yet. */
    CREATED,

    /** Money confirmed by a signed webhook — never by the client's callback. */
    PAID,

    FAILED,

    /**
     * Paid, but what was bought could not be delivered (the slot sold while the
     * buyer was paying), and the refund has not been confirmed by the provider
     * yet. Retried until it is; never left to look like an ordinary sale.
     */
    REFUND_DUE,

    REFUNDED;

    public boolean isTerminal() {
        return this != CREATED;
    }

    /** Only a CREATED order may be fulfilled, which is what makes replay safe. */
    public boolean canTransitionTo(OrderStatus target) {
        return switch (this) {
            case CREATED -> target != CREATED;
            case PAID -> target == REFUND_DUE || target == REFUNDED;
            case REFUND_DUE -> target == REFUNDED;
            case FAILED, REFUNDED -> false;
        };
    }
}
