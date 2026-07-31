package com.nivas.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.nivas.billing.BillingService;
import com.nivas.billing.OrderService;
import com.nivas.billing.dto.BillingDtos.CheckoutRequest;
import com.nivas.billing.dto.BillingDtos.CheckoutResponse;
import com.nivas.billing.gateway.MockPaymentGateway;
import com.nivas.catalog.dto.PropertyDtos.PropertyDetailResponse;
import com.nivas.common.exception.ConflictException;
import com.nivas.security.AppUserPrincipal;
import com.nivas.support.IntegrationTest;
import com.nivas.support.TestListings;

/**
 * Money: the quota that makes people pay, and the webhook that takes the money.
 *
 * <p>The webhook is the security boundary of the whole billing subsystem. It is
 * a public, unauthenticated endpoint whose entire job is to grant paid
 * entitlements, so the tests that matter most here are the ones that try to
 * abuse it — a forged signature and a replayed event.
 */
@IntegrationTest
class BillingIT {

    @Autowired
    private BillingService billingService;

    @Autowired
    private OrderService orderService;

    @Autowired
    private MockPaymentGateway gateway;

    @Autowired
    private TestListings listings;

    private AppUserPrincipal seller;

    @BeforeEach
    void setUp() {
        seller = listings.newSeller();
    }

    @Test
    @DisplayName("a new seller is on the free plan with one listing")
    void newSellersStartOnTheFreePlan() {
        var quota = billingService.listingQuota(seller.getId());

        assertThat(quota.packageCode()).isEqualTo(BillingService.FREE_PACKAGE_CODE);
        assertThat(quota.allowed()).isEqualTo(1);
        assertThat(quota.used()).isZero();
    }

    @Test
    @DisplayName("the free plan allows one live listing and blocks the second")
    void freePlanAllowsExactlyOneLiveListing() {
        listings.published(seller, "First listing, which is free", new BigDecimal("30000"));

        PropertyDetailResponse second = listings.draft(seller, "Second listing", new BigDecimal("35000"));

        assertThatThrownBy(() -> listings.publish(second.id(), seller))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining("FREE_LISTING")
                // The message has to say what to do about it, or the paywall is
                // just an error.
                .hasMessageContaining("upgrade");

        // The quota counts what is live, not what was ever created: the blocked
        // listing must not have consumed anything.
        assertThat(billingService.listingQuota(seller.getId()).used()).isEqualTo(1);
    }

    @Test
    @DisplayName("a signed webhook grants the pack, and the blocked listing then publishes")
    void payingRaisesTheQuota() {
        listings.published(seller, "First listing, which is free", new BigDecimal("30000"));
        PropertyDetailResponse second = listings.draft(seller, "Second listing", new BigDecimal("35000"));

        CheckoutResponse checkout = orderService.checkout(
                seller.getId(), new CheckoutRequest("LISTING_5", null, null));

        // Nothing is granted until the money arrives. A checkout that raised the
        // quota by itself would be a free upgrade for anyone who opened the
        // payment page and closed it.
        assertThat(billingService.listingQuota(seller.getId()).allowed()).isEqualTo(1);

        assertThat(deliver(captured(checkout.gatewayOrderId())))
                .as("a correctly signed capture should fulfil the order")
                .isTrue();

        assertThat(billingService.listingQuota(seller.getId()).allowed()).isEqualTo(5);

        PropertyDetailResponse published = listings.publish(second.id(), seller);
        assertThat(published.status().name()).isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("a replayed webhook does not grant the pack twice")
    void replayedWebhookIsIgnored() {
        CheckoutResponse first = orderService.checkout(
                seller.getId(), new CheckoutRequest("LISTING_5", null, null));
        CheckoutResponse second = orderService.checkout(
                seller.getId(), new CheckoutRequest("LISTING_25", null, null));

        String body = captured(first.gatewayOrderId());
        assertThat(deliver(body)).isTrue();
        assertThat(billingService.listingQuota(seller.getId()).packageCode()).isEqualTo("LISTING_5");

        // Providers retry until they get a 2xx, so the same event arriving twice
        // is normal traffic rather than an attack. It must be inert.
        assertThat(deliver(body))
                .as("the same event id must not be processed a second time")
                .isFalse();
        assertThat(billingService.listingQuota(seller.getId()).allowed()).isEqualTo(5);

        // And the replay must not have poisoned the transaction for whatever
        // comes next: this used to return a 500 because the duplicate-key
        // violation was caught inline, leaving the surrounding transaction
        // marked rollback-only.
        assertThat(deliver(captured(second.gatewayOrderId()))).isTrue();
        assertThat(billingService.listingQuota(seller.getId()).allowed()).isEqualTo(25);
    }

    @Test
    @DisplayName("a webhook with a forged signature grants nothing")
    void forgedSignatureIsRejected() {
        CheckoutResponse checkout = orderService.checkout(
                seller.getId(), new CheckoutRequest("LISTING_25", null, null));

        String body = captured(checkout.gatewayOrderId());

        assertThat(orderService.handleWebhook(body, "not-the-real-signature")).isFalse();
        assertThat(orderService.handleWebhook(body, null)).isFalse();

        assertThat(billingService.listingQuota(seller.getId()).packageCode())
                .as("an unsigned caller must not be able to grant themselves a pack")
                .isEqualTo(BillingService.FREE_PACKAGE_CODE);

        // The rejected body is not burned: the real provider's correctly signed
        // event for the same payment still has to work afterwards.
        assertThat(deliver(captured(checkout.gatewayOrderId()))).isTrue();
        assertThat(billingService.listingQuota(seller.getId()).allowed()).isEqualTo(25);
    }

    @Test
    @DisplayName("a failed payment leaves the seller where they were")
    void failedPaymentGrantsNothing() {
        CheckoutResponse checkout = orderService.checkout(
                seller.getId(), new CheckoutRequest("LISTING_5", null, null));

        assertThat(deliver(failed(checkout.gatewayOrderId()))).isFalse();

        assertThat(billingService.listingQuota(seller.getId()).packageCode())
                .isEqualTo(BillingService.FREE_PACKAGE_CODE);
    }

    // -- helpers -------------------------------------------------------------

    /** Signs with the same code path the verifier uses, then delivers. */
    private boolean deliver(String body) {
        return orderService.handleWebhook(body, gateway.signForTesting(body));
    }

    private static String captured(String gatewayOrderId) {
        return event(gatewayOrderId, "payment.captured", null);
    }

    private static String failed(String gatewayOrderId) {
        return event(gatewayOrderId, "payment.failed", "Card declined");
    }

    /** Shaped like the provider's body, because that is what the parser reads. */
    private static String event(String gatewayOrderId, String type, String failureReason) {
        return """
                {
                  "id": "evt_%s",
                  "event": "%s",
                  "payload": {"payment": {"entity": {
                    "id": "pay_%s",
                    "order_id": "%s",
                    "error_description": %s
                  }}}
                }
                """.formatted(
                UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                type,
                UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                gatewayOrderId,
                failureReason == null ? "null" : "\"" + failureReason + "\"");
    }
}
