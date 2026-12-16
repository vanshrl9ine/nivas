package com.nivas.billing.gateway;

import java.util.List;
import java.util.Optional;

import org.springframework.http.HttpHeaders;

/**
 * The payment provider, as the rest of the application sees it.
 *
 * <p>Deliberately narrow. Card details never reach this interface, let alone our
 * servers — the client talks to the provider's hosted checkout directly, and all
 * we ever handle is an order id, a signature, and a webhook. That keeps the
 * application out of PCI scope, which is a compliance decision as much as an
 * architectural one.
 *
 * <p>Two implementations ship: {@link MockPaymentGateway}, so the whole flow runs
 * locally with no account and no keys, and a real provider adapter for
 * real use. Which one is active is a config switch.
 */
public interface PaymentGateway {

    /** Identifier stored on every order, so rows stay attributable after a provider switch. */
    String name();

    /**
     * Registers an order with the provider.
     *
     * @param reference our own order id, echoed back on the webhook
     * @param amountPaise minor units — never a rupee decimal
     */
    GatewayOrder createOrder(String reference, long amountPaise, String currency, String description);

    /**
     * Whether a webhook body genuinely came from the provider.
     *
     * <p>The single most important method here. Without it the webhook endpoint
     * is an unauthenticated "give me a package for free" API, since anyone can
     * POST a payment-succeeded body.
     */
    boolean verifyWebhookSignature(String rawBody, String signatureHeader);

    /** The request header the provider puts its webhook signature in. */
    String signatureHeader();

    /**
     * Extracts what we need from a webhook body.
     *
     * @return empty when the event is one we do not act on, which most of them are
     */
    Optional<WebhookEvent> parseWebhook(String rawBody);

    /**
     * Extracts what we need from a webhook, headers included: a provider that
     * puts the event id in a header (Razorpay's {@code X-Razorpay-Event-Id})
     * reads it here.
     */
    default Optional<WebhookEvent> parseWebhook(String rawBody, HttpHeaders headers) {
        return parseWebhook(rawBody);
    }

    /**
     * The payments the provider holds for one of its orders, for
     * reconciliation when a webhook was lost (tech-design §A5.3).
     *
     * @throws RuntimeException when the provider could not be reached
     */
    List<GatewayPayment> fetchOrderPayments(String gatewayOrderId);

    /**
     * Whether the signature the client brought back from the provider's
     * checkout is genuine. It only starts a reconciliation: fulfilment never
     * relies on what the client says.
     */
    boolean verifyCheckoutSignature(String gatewayOrderId, String gatewayPaymentId, String signature);

    /**
     * Returns a captured payment in full.
     *
     * <p>Used when the buyer paid for something that could not be delivered.
     * Must be idempotent for the same {@code reference}: the caller retries
     * until it gets an answer, and a provider that refunded twice on a retry
     * would turn a recovery path into a loss. Real providers take an
     * idempotency key for exactly this.
     *
     * @param reference our order id, sent as the idempotency key
     * @return the provider's refund id
     * @throws RuntimeException when the provider could not be reached or refused;
     *                          the caller keeps the refund due and tries again
     */
    String refund(String gatewayPaymentId, long amountPaise, String reference);

    /** The public key the checkout widget is opened with (never a secret). */
    String publicKey();

    /** One payment the provider holds for an order. */
    record GatewayPayment(String id, String status, long amountPaise, String currency, String errorReason) {

        public boolean captured() {
            return "captured".equals(status);
        }
    }

    /** What the client needs to open the provider's checkout. */
    record GatewayOrder(String gatewayOrderId, String publicKey, long amountPaise, String currency) {
    }

    /**
     * The normalised subset of a provider event that fulfilment cares about.
     * {@code amountPaise} and {@code currency} are what the provider says was
     * captured; a capture that does not match its order is not fulfilled
     * (BE2-08). Null when the provider's event does not state them.
     */
    record WebhookEvent(
            String eventId,
            String eventType,
            String gatewayOrderId,
            String gatewayPaymentId,
            boolean paid,
            String failureReason,
            Long amountPaise,
            String currency) {
    }
}
