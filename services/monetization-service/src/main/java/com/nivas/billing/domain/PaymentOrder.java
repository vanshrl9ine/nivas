package com.nivas.billing.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

import com.nivas.common.AuditableEntity;
import com.nivas.common.exception.BadRequestException;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

/**
 * One attempt to buy a package.
 *
 * <p>Named {@code PaymentOrder} rather than {@code Order} because {@code ORDER}
 * is a SQL keyword and the shadowing gets tedious.
 *
 * <p>The amount is copied from the package at creation rather than read through
 * a relation. A price change must never retroactively alter what somebody was
 * charged, and a dispute is settled by what this row says.
 */
@Entity
@Table(name = "orders")
public class PaymentOrder extends AuditableEntity {

    @Id
    @GeneratedValue
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    /** From the caller's token. Users live in identity-service; no join, no foreign key. */
    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "package_id", nullable = false)
    private SalesPackage salesPackage;

    /** The listing being promoted. Null when buying listing quota. */
    @Column(name = "property_id")
    private UUID propertyId;

    /** What a placement was bought for: a city or a locality slug. Null for national surfaces. */
    @Column(name = "city", length = 80)
    private String city;

    @Column(name = "list_price_paise", nullable = false)
    private long listPricePaise;

    @Column(name = "discount_paise", nullable = false)
    private long discountPaise;

    /** What is charged: list price minus discount, GST included. */
    @Column(name = "amount_paise", nullable = false)
    private long amountPaise;

    @Column(name = "coupon_id")
    private UUID couponId;

    @Column(name = "coupon_code", length = 32)
    private String couponCode;

    /** The buyer's state, for GST place of supply. Null means the seller's own state. */
    @Column(name = "buyer_state", length = 80)
    private String buyerState;

    /**
     * GA's client id from the buyer's browser, sent at checkout only with
     * analytics consent (BE2-26); used for the server-side purchase and
     * nothing else.
     */
    @Column(name = "ga_client_id", length = 64)
    private String gaClientId;

    @Column(name = "currency", nullable = false, length = 3)
    private String currency = "INR";

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private OrderStatus status = OrderStatus.PENDING;

    @Column(name = "gateway", nullable = false, length = 24)
    private String gateway;

    /** The buyer's Idempotency-Key for the checkout that created it (BE2-08). */
    @Column(name = "idempotency_key", length = 80)
    private String idempotencyKey;

    @Column(name = "gateway_order_id", length = 120)
    private String gatewayOrderId;

    @Column(name = "gateway_payment_id", length = 120)
    private String gatewayPaymentId;

    @Column(name = "failure_reason", length = 400)
    private String failureReason;

    @Column(name = "paid_at")
    private Instant paidAt;

    @Column(name = "gateway_refund_id", length = 120)
    private String gatewayRefundId;

    @Column(name = "refunded_at")
    private Instant refundedAt;

    /** Unpaid past this, the order expires (checkout time + NIVAS_ORDER_PENDING_TTL). */
    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    /** The order this one retried, if any. */
    @Column(name = "retry_of")
    private UUID retryOf;

    protected PaymentOrder() {
        // for JPA
    }

    public PaymentOrder(UUID userId, SalesPackage salesPackage, UUID propertyId, String city, String gateway,
            String buyerState) {
        this.userId = userId;
        this.salesPackage = salesPackage;
        this.propertyId = propertyId;
        this.city = city;
        this.gateway = gateway;
        this.buyerState = buyerState;
        // Snapshotted deliberately — see the class javadoc.
        this.listPricePaise = salesPackage.getPricePaise();
        this.amountPaise = this.listPricePaise;
        this.currency = salesPackage.getCurrency();
    }

    /**
     * Applies a coupon's discount. Called once, at checkout, after the
     * redemption has been counted — the price is fixed from then on.
     */
    public void applyDiscount(UUID couponId, String couponCode, long discountPaise) {
        if (discountPaise < 0 || discountPaise >= listPricePaise) {
            throw new BadRequestException("A discount must leave something to pay");
        }
        this.couponId = couponId;
        this.couponCode = couponCode;
        this.discountPaise = discountPaise;
        this.amountPaise = listPricePaise - discountPaise;
    }

    public void expiresAt(Instant when) {
        this.expiresAt = when;
    }

    public void retries(UUID earlierOrderId) {
        this.retryOf = earlierOrderId;
    }

    public void useGaClientId(String clientId) {
        this.gaClientId = clientId;
    }

    /** Unpaid past its time. A PENDING or FAILED order expires. */
    public boolean expire() {
        if (status != OrderStatus.PENDING && status != OrderStatus.FAILED) {
            return false;
        }
        this.status = OrderStatus.EXPIRED;
        this.failureReason = "expired";
        return true;
    }

    /** The buyer gave up. Only a PENDING order can be cancelled. */
    public boolean cancel() {
        if (status != OrderStatus.PENDING) {
            return false;
        }
        this.status = OrderStatus.CANCELLED;
        this.failureReason = "cancelled";
        return true;
    }

    /**
     * The buyer started again from this order with {@code /retry} (B2-W2-1).
     * A FAILED order is still payable on its provider order, so it is closed
     * here: any capture after this is a late capture and is refunded. EXPIRED
     * and CANCELLED are closed already.
     *
     * @return whether this changed the order
     */
    public boolean supersede() {
        if (status != OrderStatus.FAILED) {
            return false;
        }
        this.status = OrderStatus.CANCELLED;
        this.failureReason = "retried";
        return true;
    }

    /**
     * Money arrived for an order that had already expired or been cancelled:
     * it is owed back (tech-design §A5.3).
     */
    public void markLateCapture(String gatewayPaymentId) {
        if (!status.canTransitionTo(OrderStatus.REFUND_DUE)) {
            throw new IllegalStateException("A " + status + " order cannot owe a refund for a late capture");
        }
        this.status = OrderStatus.REFUND_DUE;
        this.gatewayPaymentId = gatewayPaymentId;
        this.failureReason = "late_capture";
    }

    public void attachGatewayOrder(String gatewayOrderId) {
        this.gatewayOrderId = gatewayOrderId;
    }

    /**
     * Records a confirmed payment.
     *
     * <p>Returns false when the order is already paid rather than throwing.
     * Webhook delivery is at-least-once, so a repeat is expected traffic, not an
     * error — and the caller needs to know not to fulfil twice.
     */
    public boolean markPaid(String gatewayPaymentId, Instant when) {
        if (status == OrderStatus.PAID) {
            return false;
        }
        if (!status.canTransitionTo(OrderStatus.PAID)) {
            throw new BadRequestException("Cannot mark a " + status + " order as paid");
        }
        this.status = OrderStatus.PAID;
        this.gatewayPaymentId = gatewayPaymentId;
        this.paidAt = when;
        this.failureReason = null;
        return true;
    }

    public boolean markFailed(String reason) {
        if (status.isTerminal()) {
            return false;
        }
        this.status = OrderStatus.FAILED;
        this.failureReason = reason != null && reason.length() > 400 ? reason.substring(0, 400) : reason;
        return true;
    }

    /**
     * The buyer paid for something that can no longer be delivered. The money
     * is owed back; until the provider confirms the refund the order says so,
     * rather than looking like a sale or like a failed payment.
     */
    public void markRefundDue(String reason) {
        if (!status.canTransitionTo(OrderStatus.REFUND_DUE)) {
            throw new IllegalStateException("Cannot owe a refund on a " + status + " order");
        }
        this.status = OrderStatus.REFUND_DUE;
        this.failureReason = reason;
    }

    public void markRefunded(String gatewayRefundId, Instant when) {
        if (!status.canTransitionTo(OrderStatus.REFUNDED)) {
            throw new IllegalStateException("Cannot refund a " + status + " order");
        }
        this.status = OrderStatus.REFUNDED;
        this.gatewayRefundId = gatewayRefundId;
        this.refundedAt = when;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public UUID getRetryOf() {
        return retryOf;
    }

    public String getGatewayRefundId() {
        return gatewayRefundId;
    }

    public Instant getRefundedAt() {
        return refundedAt;
    }

    public boolean isPaid() {
        return status == OrderStatus.PAID;
    }

    public UUID getId() {
        return id;
    }

    public UUID getUserId() {
        return userId;
    }

    public long getListPricePaise() {
        return listPricePaise;
    }

    public long getDiscountPaise() {
        return discountPaise;
    }

    public UUID getCouponId() {
        return couponId;
    }

    public String getCouponCode() {
        return couponCode;
    }

    public String getBuyerState() {
        return buyerState;
    }

    public String getGaClientId() {
        return gaClientId;
    }

    public SalesPackage getSalesPackage() {
        return salesPackage;
    }

    public UUID getPropertyId() {
        return propertyId;
    }

    public String getCity() {
        return city;
    }

    public long getAmountPaise() {
        return amountPaise;
    }

    public String getCurrency() {
        return currency;
    }

    public OrderStatus getStatus() {
        return status;
    }

    public String getGateway() {
        return gateway;
    }

    public void useIdempotencyKey(String key) {
        this.idempotencyKey = key;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public String getGatewayOrderId() {
        return gatewayOrderId;
    }

    public String getGatewayPaymentId() {
        return gatewayPaymentId;
    }

    public String getFailureReason() {
        return failureReason;
    }

    public Instant getPaidAt() {
        return paidAt;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof PaymentOrder order) || id == null) {
            return false;
        }
        return id.equals(order.id);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(id);
    }
}
