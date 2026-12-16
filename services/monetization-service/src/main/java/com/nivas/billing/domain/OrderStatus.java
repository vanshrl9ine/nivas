package com.nivas.billing.domain;

/**
 * Where a payment attempt got to (§3.14, tech-design §A5.3):
 * PENDING → PAID | FAILED | EXPIRED | CANCELLED, and the refund states.
 */
public enum OrderStatus {

    /** Created locally and at the gateway; the buyer has not paid yet. */
    PENDING,

    /** Money confirmed by a signed webhook or by asking the provider — never by the client's word. */
    PAID,

    /**
     * The last attempt was declined, or the capture did not match the order.
     * Not final: a buyer who retries a declined card on the same provider
     * order produces a capture afterwards, and money taken must be honoured.
     * It keeps its coupon use until it expires (at the order's TTL, like a
     * PENDING one) or the buyer retries it, which cancels it (B2-W2-1/3).
     */
    FAILED,

    /** Not paid within {@code NIVAS_ORDER_PENDING_TTL}. A capture after this is refunded. */
    EXPIRED,

    /**
     * The buyer gave up before paying, or retried a FAILED order with a new
     * one ({@code failureReason} {@code retried}). A capture after this is
     * refunded.
     */
    CANCELLED,

    /**
     * Money was taken that cannot be kept: the slot sold while the buyer was
     * paying, or the capture came after the order expired or was cancelled.
     * The refund has not been confirmed by the provider yet; retried until it
     * is, never left to look like an ordinary sale.
     */
    REFUND_DUE,

    REFUNDED;

    public boolean isTerminal() {
        return this != PENDING;
    }

    /** Whether a buyer may start again from this order with {@code /retry}. */
    public boolean isRetryable() {
        return this == FAILED || this == EXPIRED || this == CANCELLED;
    }

    /**
     * Only an unpaid order (PENDING, or FAILED by an earlier declined attempt)
     * may be paid, and PAID is never re-entered, which is what makes replay
     * safe. A FAILED order is closed by expiry or by a retry. An EXPIRED or CANCELLED order can only come to owe a refund.
     */
    public boolean canTransitionTo(OrderStatus target) {
        return switch (this) {
            case PENDING -> target != PENDING;
            case FAILED -> target == PAID || target == EXPIRED || target == CANCELLED;
            case EXPIRED, CANCELLED -> target == REFUND_DUE;
            case PAID -> target == REFUND_DUE || target == REFUNDED;
            case REFUND_DUE -> target == REFUNDED;
            case REFUNDED -> false;
        };
    }
}
