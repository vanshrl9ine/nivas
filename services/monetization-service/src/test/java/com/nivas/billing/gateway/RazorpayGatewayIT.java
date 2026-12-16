package com.nivas.billing.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

import com.nivas.billing.lifecycle.ReconciliationJob;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.identity.Role;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.messaging.EventCodec;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * BE2-19: the Razorpay adapter and the order lifecycle against an in-process
 * Razorpay stand-in (a JDK {@code HttpServer}; WireMock is not available
 * offline). The stand-in checks Basic auth, keeps the orders, payments and
 * refunds it was asked for, and counts refund calls.
 */
@RequiresDocker
@ActiveProfiles("test")
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "nivas.payments.gateway=razorpay",
        "nivas.payments.razorpay.key-id=" + RazorpayGatewayIT.KEY_ID,
        "nivas.payments.razorpay.key-secret=" + RazorpayGatewayIT.KEY_SECRET,
        "nivas.payments.razorpay.webhook-secret=" + RazorpayGatewayIT.WEBHOOK_SECRET,
        "nivas.payments.order-ttl=PT2S",
        "nivas.payments.reconcile-after=PT1S",
        // The jobs are run by the tests, not by the clock.
        "nivas.billing.expiry-enabled=false" })
@Import({ Containers.Postgres.class, Containers.Kafka.class })
class RazorpayGatewayIT {

    static final String KEY_ID = "rzp_test_it000000000001";
    static final String KEY_SECRET = "it-razorpay-key-secret-0123456789";
    static final String WEBHOOK_SECRET = "it-razorpay-webhook-secret-0123456789";

    static final RazorpayStandIn RAZORPAY = RazorpayStandIn.start();

    @DynamicPropertySource
    static void razorpay(DynamicPropertyRegistry registry) {
        registry.add("nivas.payments.razorpay.base-url", RAZORPAY::baseUrl);
    }

    @AfterAll
    static void stop() {
        RAZORPAY.server.stop(0);
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    KafkaTemplate<String, String> kafka;

    @Autowired
    EventCodec codec;

    @Autowired
    ReconciliationJob reconciliation;

    RestClient http;

    @BeforeEach
    void setUp() {
        http = RestClient.builder()
                .baseUrl("http://localhost:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> {
                })
                .build();
        RAZORPAY.failOrders = false;
    }

    // -- paying ------------------------------------------------------------------

    @Test
    void aListingPackIsPaidWithEntitlementInvoiceAndReceiptAndOnlyOnce() {
        UUID seller = UUID.randomUUID();
        int ordersBefore = RAZORPAY.ordersCreated.get();
        var response = post("/api/v1/checkout", seller, Map.of("packageCode", "LISTING_5"));
        assertThat(response.getStatusCode().value()).as("%s", response.getBody()).isEqualTo(201);
        JsonNode checkout = response.getBody();

        // The §3.14 gateway block, in paise, with the public key id and no secret.
        assertThat(checkout.path("status").asString()).isEqualTo("PENDING");
        assertThat(checkout.path("amount").decimalValue()).isEqualByComparingTo("999");
        assertThat(checkout.path("expiresAt").asString()).isNotBlank();
        JsonNode gateway = checkout.path("gateway");
        assertThat(gateway.path("name").asString()).isEqualTo("razorpay");
        assertThat(gateway.path("keyId").asString()).isEqualTo(KEY_ID);
        assertThat(gateway.path("gatewayOrderId").asString()).startsWith("order_");
        assertThat(gateway.path("amountPaise").asLong()).isEqualTo(99_900);
        assertThat(gateway.path("currency").asString()).isEqualTo("INR");
        assertThat(checkout.toString()).doesNotContain(KEY_SECRET).doesNotContain(WEBHOOK_SECRET);

        // Created at Razorpay with Basic auth, in paise, with our order id as the receipt.
        assertThat(RAZORPAY.ordersCreated.get()).isEqualTo(ordersBefore + 1);
        JsonNode created = RAZORPAY.orders.get(gateway.path("gatewayOrderId").asString());
        assertThat(created.path("amount").asLong()).isEqualTo(99_900);
        assertThat(created.path("receipt").asString()).isEqualTo(checkout.path("orderId").asString());

        String body = captured(gateway.path("gatewayOrderId").asString(), "pay_" + shortId(), 99_900, "INR");
        String eventId = "evt_" + shortId();
        var paid = webhook(body, sign(body), eventId);
        assertThat(paid.getStatusCode().value()).isEqualTo(200);
        assertThat(paid.getBody().path("fulfilled").asBoolean()).isTrue();

        assertThat(entitlement(seller)).isEqualTo("LISTING_5");
        assertThat(get("/api/v1/orders/" + checkout.path("orderId").asString() + "/invoice", seller)
                .getStatusCode().value()).isEqualTo(200);
        assertThat(notices(seller, "billing.receipt")).isEqualTo(1);

        // The same event again, and the same payment as order.paid: no second fulfilment.
        assertThat(webhook(body, sign(body), eventId).getBody().path("fulfilled").asBoolean()).isFalse();
        String orderPaid = orderPaid(gateway.path("gatewayOrderId").asString(),
                RazorpayStandIn.paymentIdIn(body), 99_900);
        assertThat(webhook(orderPaid, sign(orderPaid), "evt_" + shortId()).getBody().path("fulfilled")
                .asBoolean()).isFalse();
        assertThat(outbox(EventTypes.ORDER_PAID, seller)).isEqualTo(1);
        assertThat(notices(seller, "billing.receipt")).isEqualTo(1);
    }

    @Test
    void aBadSignatureOrAWrongAmountIsNotFulfilled() {
        UUID seller = UUID.randomUUID();
        JsonNode checkout = checkout(seller, "LISTING_5");
        String gatewayOrderId = checkout.path("gateway").path("gatewayOrderId").asString();
        String body = captured(gatewayOrderId, "pay_" + shortId(), 99_900, "INR");

        var forged = webhook(body, "f".repeat(64), "evt_" + shortId());
        assertThat(forged.getStatusCode().value()).isEqualTo(401);
        assertThat(forged.getBody().path("code").asString()).isEqualTo("invalid_signature");
        // Signed with the mock's header and secret: still not Razorpay's.
        var otherHeader = http.post().uri("/api/v1/payments/webhook").contentType(MediaType.APPLICATION_JSON)
                .header("X-Nivas-Signature", sign(body)).body(body).retrieve().toEntity(JsonNode.class);
        assertThat(otherHeader.getStatusCode().value()).isEqualTo(401);
        assertThat(status(checkout, seller)).isEqualTo("PENDING");

        String cheap = captured(gatewayOrderId, "pay_" + shortId(), 100, "INR");
        assertThat(webhook(cheap, sign(cheap), "evt_" + shortId()).getBody().path("fulfilled").asBoolean())
                .isFalse();
        JsonNode order = order(checkout, seller);
        assertThat(order.path("status").asString()).isEqualTo("FAILED");
        assertThat(order.path("failureReason").asString()).isEqualTo("amount_mismatch");
        assertThat(entitlement(seller)).isNotEqualTo("LISTING_5");
    }

    @Test
    void aFailedPaymentKeepsOnlyTheErrorCode() {
        UUID seller = UUID.randomUUID();
        JsonNode checkout = checkout(seller, "LISTING_5");
        String failed = """
                {"entity":"event","event":"payment.failed","contains":["payment"],"payload":{"payment":{"entity":\
                {"id":"pay_%s","entity":"payment","amount":99900,"currency":"INR","status":"failed",\
                "order_id":"%s","error_code":"BAD_REQUEST_ERROR","error_reason":"payment_declined",\
                "error_description":"Your card ending 4242 was declined by the issuing bank"}}}}"""
                .formatted(shortId(), checkout.path("gateway").path("gatewayOrderId").asString());
        assertThat(webhook(failed, sign(failed), "evt_" + shortId()).getStatusCode().value()).isEqualTo(200);
        JsonNode order = order(checkout, seller);
        assertThat(order.path("status").asString()).isEqualTo("FAILED");
        assertThat(order.path("failureReason").asString()).isEqualTo("payment_declined");
    }

    // -- the lifecycle -------------------------------------------------------------

    @Test
    void anOrderUnpaidPastItsTtlExpiresGivesItsCouponBackAndCanBeRetried() {
        String code = "TTL" + shortId().toUpperCase();
        post("/api/v1/admin/coupons", UUID.randomUUID(), Role.ADMIN,
                Map.of("code", code, "amountOffPaise", 10_000, "maxRedemptions", 1));
        UUID seller = UUID.randomUUID();
        JsonNode checkout = checkout(seller, Map.of("packageCode", "LISTING_5", "couponCode", code));
        assertThat(couponUses(code)).isEqualTo(1);

        // Not yet: the TTL (PT2S here) has not passed.
        assertThat(runOrderExpiry().path("job").asString()).isEqualTo("order-expiry");
        assertThat(status(checkout, seller)).isEqualTo("PENDING");

        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(500)).untilAsserted(() -> {
            runOrderExpiry();
            assertThat(status(checkout, seller)).isEqualTo("EXPIRED");
        });
        assertThat(couponUses(code)).isZero();
        assertThat(order(checkout, seller).path("failureReason").asString()).isEqualTo("expired");

        // Only an admin may run jobs.
        assertThat(http.post().uri("/api/v1/admin/billing/jobs/order-expiry/run")
                .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.user(seller, Role.OWNER)))
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(403);
        assertThat(http.post().uri("/api/v1/admin/billing/jobs/no-such-job/run")
                .header(HttpHeaders.AUTHORIZATION, admin())
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(404);

        // Retry: a new order with a new Razorpay order, for the same purchase.
        int ordersBefore = RAZORPAY.ordersCreated.get();
        var retried = post("/api/v1/orders/" + checkout.path("orderId").asString() + "/retry", seller, Map.of());
        assertThat(retried.getStatusCode().value()).as("%s", retried.getBody()).isEqualTo(201);
        assertThat(retried.getBody().path("orderId").asString()).isNotEqualTo(checkout.path("orderId").asString());
        assertThat(retried.getBody().path("gateway").path("gatewayOrderId").asString())
                .isNotEqualTo(checkout.path("gateway").path("gatewayOrderId").asString());
        assertThat(retried.getBody().path("couponCode").asString()).isEqualTo(code);
        assertThat(RAZORPAY.ordersCreated.get()).isEqualTo(ordersBefore + 1);
        assertThat(order(retried.getBody(), seller).path("retryOf").asString())
                .isEqualTo(checkout.path("orderId").asString());

        // A pending order is not retried, and nobody else's is visible.
        var again = post("/api/v1/orders/" + retried.getBody().path("orderId").asString() + "/retry", seller,
                Map.of());
        assertThat(again.getStatusCode().value()).isEqualTo(409);
        assertThat(again.getBody().path("code").asString()).isEqualTo("order_not_retryable");
        assertThat(post("/api/v1/orders/" + checkout.path("orderId").asString() + "/retry", UUID.randomUUID(),
                Map.of()).getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void aCancelledBoostFreesNothingItHeldAndALateCaptureIsRefundedOnce() {
        String city = "Cancelpur-" + shortId();
        UUID seller = UUID.randomUUID();
        UUID listing = UUID.randomUUID();
        publishListing(listing, seller, city);
        int freeBefore = freeSlots("BOOST_CITY_HOME", city, "CITY_HOME_FEATURED");

        JsonNode checkout = checkout(seller, Map.of("packageCode", "BOOST_CITY_HOME", "listingId", listing.toString()));
        var cancelled = post("/api/v1/orders/" + checkout.path("orderId").asString() + "/cancel", seller, Map.of());
        assertThat(cancelled.getStatusCode().value()).isEqualTo(200);
        assertThat(cancelled.getBody().path("status").asString()).isEqualTo("CANCELLED");
        assertThat(freeSlots("BOOST_CITY_HOME", city, "CITY_HOME_FEATURED")).isEqualTo(freeBefore);
        var twice = post("/api/v1/orders/" + checkout.path("orderId").asString() + "/cancel", seller, Map.of());
        assertThat(twice.getStatusCode().value()).isEqualTo(409);
        assertThat(twice.getBody().path("code").asString()).isEqualTo("order_not_pending");

        // The buyer paid anyway in the window still open: refunded in full, once.
        String paymentId = "pay_" + shortId();
        long amount = checkout.path("gateway").path("amountPaise").asLong();
        String body = captured(checkout.path("gateway").path("gatewayOrderId").asString(), paymentId, amount, "INR");
        String eventId = "evt_" + shortId();
        assertThat(webhook(body, sign(body), eventId).getBody().path("fulfilled").asBoolean()).isFalse();

        JsonNode order = order(checkout, seller);
        assertThat(order.path("status").asString()).isEqualTo("REFUNDED");
        assertThat(order.path("failureReason").asString()).isEqualTo("late_capture");
        assertThat(RAZORPAY.refundCalls(paymentId)).isEqualTo(1);
        assertThat(RAZORPAY.refunds.get(paymentId).getFirst().path("notes").path("reference").asString())
                .isEqualTo(checkout.path("orderId").asString());
        assertThat(RAZORPAY.refunds.get(paymentId).getFirst().path("amount").asLong()).isEqualTo(amount);
        assertThat(notices(seller, "billing.refund_issued")).isEqualTo(1);
        assertThat(outbox(EventTypes.ORDER_PAID, seller)).isZero();

        // Redelivered, and again as order.paid: no second refund.
        webhook(body, sign(body), eventId);
        String orderPaid = orderPaid(checkout.path("gateway").path("gatewayOrderId").asString(), paymentId, amount);
        webhook(orderPaid, sign(orderPaid), "evt_" + shortId());
        assertThat(RAZORPAY.refundCalls(paymentId)).isEqualTo(1);
        assertThat(notices(seller, "billing.refund_issued")).isEqualTo(1);
    }

    /**
     * Review B2-W2-1 (webhook path): the first payment of a FAILED order that
     * the buyer has retried lands after the retry was paid. It is refunded;
     * no second placement, invoice or receipt. A second retry is refused.
     */
    @Test
    void aRetriedOrdersLatePaymentIsRefundedAndNotFulfilledTwice() {
        String city = "Retrypur-" + shortId();
        UUID seller = UUID.randomUUID();
        UUID listing = UUID.randomUUID();
        publishListing(listing, seller, city);
        String code = "RTY" + shortId().toUpperCase();
        post("/api/v1/admin/coupons", UUID.randomUUID(), Role.ADMIN,
                Map.of("code", code, "amountOffPaise", 10_000, "maxRedemptions", 1));

        JsonNode first = checkout(seller, Map.of("packageCode", "BOOST_CITY_HOME", "listingId", listing.toString(),
                "couponCode", code));
        String firstId = first.path("orderId").asString();
        String firstGatewayOrder = first.path("gateway").path("gatewayOrderId").asString();
        String declined = failed(firstGatewayOrder);
        webhook(declined, sign(declined), "evt_" + shortId());
        assertThat(status(first, seller)).isEqualTo("FAILED");
        // B2-W2-3: the declined order keeps its coupon use.
        assertThat(couponUses(code)).isEqualTo(1);

        var retried = post("/api/v1/orders/" + firstId + "/retry", seller, Map.of());
        assertThat(retried.getStatusCode().value()).as("%s", retried.getBody()).isEqualTo(201);
        assertThat(retried.getBody().path("couponCode").asString()).isEqualTo(code);
        assertThat(couponUses(code)).isEqualTo(1);
        JsonNode closed = order(first, seller);
        assertThat(closed.path("status").asString()).isEqualTo("CANCELLED");
        assertThat(closed.path("failureReason").asString()).isEqualTo("retried");
        var twice = post("/api/v1/orders/" + firstId + "/retry", seller, Map.of());
        assertThat(twice.getStatusCode().value()).isEqualTo(409);
        assertThat(twice.getBody().path("code").asString()).isEqualTo("order_not_retryable");

        JsonNode second = retried.getBody();
        String secondBody = captured(second.path("gateway").path("gatewayOrderId").asString(), "pay_" + shortId(),
                second.path("gateway").path("amountPaise").asLong(), "INR");
        assertThat(webhook(secondBody, sign(secondBody), "evt_" + shortId()).getBody().path("fulfilled")
                .asBoolean()).isTrue();

        // The bank late-authorises the first attempt, and Razorpay captures it.
        String latePayment = "pay_" + shortId();
        long firstAmount = first.path("gateway").path("amountPaise").asLong();
        String late = captured(firstGatewayOrder, latePayment, firstAmount, "INR");
        assertThat(webhook(late, sign(late), "evt_" + shortId()).getBody().path("fulfilled").asBoolean())
                .isFalse();

        JsonNode refunded = order(first, seller);
        assertThat(refunded.path("status").asString()).isEqualTo("REFUNDED");
        assertThat(refunded.path("failureReason").asString()).isEqualTo("late_capture");
        assertThat(RAZORPAY.refundCalls(latePayment)).isEqualTo(1);
        assertThat(placementCount(firstId)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM invoices WHERE order_id = ?::uuid", Long.class,
                firstId)).isZero();
        assertThat(placementCount(second.path("orderId").asString())).isPositive();
        assertThat(outbox(EventTypes.ORDER_PAID, seller)).isEqualTo(1);
        assertThat(notices(seller, "billing.receipt")).isEqualTo(1);
        assertThat(notices(seller, "billing.refund_issued")).isEqualTo(1);
        assertThat(couponUses(code)).isEqualTo(1);
    }

    /**
     * Review B2-W2-1 (confirm path) and B2-W2-2: a retried order's late
     * payment reported through confirm, and a cancelled order's capture whose
     * webhook never came, both reach the late-capture refund.
     */
    @Test
    void aClosedOrdersCaptureIsRefundedThroughConfirmAndThroughReconciliation() {
        UUID seller = UUID.randomUUID();
        JsonNode first = checkout(seller, "LISTING_5");
        String firstId = first.path("orderId").asString();
        String gatewayOrderId = first.path("gateway").path("gatewayOrderId").asString();
        String declined = failed(gatewayOrderId);
        webhook(declined, sign(declined), "evt_" + shortId());
        assertThat(post("/api/v1/orders/" + firstId + "/retry", seller, Map.of()).getStatusCode().value())
                .isEqualTo(201);

        String paymentId = "pay_" + shortId();
        RAZORPAY.pay(gatewayOrderId, paymentId, 99_900, "INR");
        var confirmed = post("/api/v1/orders/" + firstId + "/confirm", seller, Map.of("gatewayOrderId",
                gatewayOrderId, "gatewayPaymentId", paymentId,
                "signature", hmac(gatewayOrderId + "|" + paymentId, KEY_SECRET)));
        assertThat(confirmed.getStatusCode().value()).as("%s", confirmed.getBody()).isEqualTo(200);
        assertThat(confirmed.getBody().path("status").asString()).isIn("REFUND_DUE", "REFUNDED");
        assertThat(status(first, seller)).isEqualTo("REFUNDED");
        assertThat(RAZORPAY.refundCalls(paymentId)).isEqualTo(1);
        assertThat(outbox(EventTypes.ORDER_PAID, seller)).isZero();

        // Cancelled, then paid in the still-open window, and the webhook is lost.
        UUID buyer = UUID.randomUUID();
        JsonNode cancelled = checkout(buyer, "LISTING_5");
        assertThat(post("/api/v1/orders/" + cancelled.path("orderId").asString() + "/cancel", buyer, Map.of())
                .getStatusCode().value()).isEqualTo(200);
        String lostPayment = "pay_" + shortId();
        RAZORPAY.pay(cancelled.path("gateway").path("gatewayOrderId").asString(), lostPayment, 99_900, "INR");
        await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(500)).untilAsserted(() -> {
            reconciliation.run();
            assertThat(status(cancelled, buyer)).isEqualTo("REFUNDED");
        });
        assertThat(order(cancelled, buyer).path("failureReason").asString()).isEqualTo("late_capture");
        assertThat(RAZORPAY.refundCalls(lostPayment)).isEqualTo(1);
        reconciliation.run();
        assertThat(RAZORPAY.refundCalls(lostPayment)).isEqualTo(1);
    }

    /**
     * Review B2-W2-3: a declined attempt then a capture on the same Razorpay
     * order is paid at the discounted price with the coupon use still counted.
     */
    @Test
    void aDeclineThenACaptureOnTheSameOrderKeepsTheCouponUse() {
        String code = "KEEP" + shortId().toUpperCase();
        post("/api/v1/admin/coupons", UUID.randomUUID(), Role.ADMIN,
                Map.of("code", code, "amountOffPaise", 10_000, "maxRedemptions", 1));
        UUID seller = UUID.randomUUID();
        JsonNode checkout = checkout(seller, Map.of("packageCode", "LISTING_5", "couponCode", code));
        String gatewayOrderId = checkout.path("gateway").path("gatewayOrderId").asString();
        String declined = failed(gatewayOrderId);
        webhook(declined, sign(declined), "evt_" + shortId());
        assertThat(status(checkout, seller)).isEqualTo("FAILED");
        assertThat(couponUses(code)).isEqualTo(1);
        // Nobody else can take the use while the order can still be paid.
        assertThat(post("/api/v1/checkout", UUID.randomUUID(), Map.of("packageCode", "LISTING_5", "couponCode", code))
                .getStatusCode().value()).isEqualTo(409);

        String body = captured(gatewayOrderId, "pay_" + shortId(), checkout.path("gateway").path("amountPaise")
                .asLong(), "INR");
        assertThat(webhook(body, sign(body), "evt_" + shortId()).getBody().path("fulfilled").asBoolean()).isTrue();
        assertThat(status(checkout, seller)).isEqualTo("PAID");
        assertThat(couponUses(code)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM coupon_redemptions WHERE order_id = ?::uuid",
                Long.class, checkout.path("orderId").asString())).isEqualTo(1);
    }

    /**
     * Review B2-W2-4: the listing is taken down between checkout and capture.
     * The capture is refunded and no slot is booked.
     */
    @Test
    void aCaptureForAListingClosedSinceCheckoutIsRefundedAndBooksNothing() {
        String city = "Closedpur-" + shortId();
        UUID seller = UUID.randomUUID();
        UUID listing = UUID.randomUUID();
        publishListing(listing, seller, city);
        int freeBefore = freeSlots("BOOST_CITY_HOME", city, "CITY_HOME_FEATURED");
        JsonNode checkout = checkout(seller, Map.of("packageCode", "BOOST_CITY_HOME", "listingId", listing.toString()));

        publishListing(listing, seller, city, 2, PropertyStatus.ARCHIVED);
        await().atMost(Duration.ofSeconds(30)).until(() -> "ARCHIVED".equals(jdbc.query(
                "SELECT status FROM listing_ref WHERE id = ?", rs -> rs.next() ? rs.getString(1) : null, listing)));

        String paymentId = "pay_" + shortId();
        String body = captured(checkout.path("gateway").path("gatewayOrderId").asString(), paymentId,
                checkout.path("gateway").path("amountPaise").asLong(), "INR");
        assertThat(webhook(body, sign(body), "evt_" + shortId()).getBody().path("fulfilled").asBoolean()).isFalse();

        JsonNode order = order(checkout, seller);
        assertThat(order.path("status").asString()).isEqualTo("REFUNDED");
        assertThat(order.path("failureReason").asString()).isEqualTo("listing_closed");
        assertThat(RAZORPAY.refundCalls(paymentId)).isEqualTo(1);
        assertThat(placementCount(checkout.path("orderId").asString())).isZero();
        assertThat(freeSlots("BOOST_CITY_HOME", city, "CITY_HOME_FEATURED")).isEqualTo(freeBefore);
        assertThat(notices(seller, "billing.refund_issued")).isEqualTo(1);
        assertThat(outbox(EventTypes.ORDER_PAID, seller)).isZero();
    }

    @Test
    void aCaptureForASlotTakenMeanwhileIsRefundedOnceAndTheBuyerTold() {
        String city = "Racepur-" + shortId();
        UUID late = UUID.randomUUID();
        UUID lateListing = UUID.randomUUID();
        UUID early = UUID.randomUUID();
        UUID earlyListing = UUID.randomUUID();
        publishListing(lateListing, late, city);
        publishListing(earlyListing, early, city);

        JsonNode maximizer = checkout(late,
                Map.of("packageCode", "AUDIENCE_MAXIMIZER", "listingId", lateListing.toString()));
        JsonNode boost = checkout(early, Map.of("packageCode", "BOOST_CITY_HOME", "listingId", earlyListing.toString()));

        String earlyBody = captured(boost.path("gateway").path("gatewayOrderId").asString(), "pay_" + shortId(),
                boost.path("gateway").path("amountPaise").asLong(), "INR");
        assertThat(webhook(earlyBody, sign(earlyBody), "evt_" + shortId()).getBody().path("fulfilled")
                .asBoolean()).isTrue();

        String paymentId = "pay_" + shortId();
        String lateBody = captured(maximizer.path("gateway").path("gatewayOrderId").asString(), paymentId,
                maximizer.path("gateway").path("amountPaise").asLong(), "INR");
        assertThat(webhook(lateBody, sign(lateBody), "evt_" + shortId()).getBody().path("fulfilled").asBoolean())
                .isFalse();

        JsonNode order = order(maximizer, late);
        assertThat(order.path("status").asString()).isEqualTo("REFUNDED");
        assertThat(order.path("failureReason").asString()).isEqualTo("slot_unavailable");
        assertThat(RAZORPAY.refundCalls(paymentId)).isEqualTo(1);
        assertThat(notices(late, "billing.refund_issued")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM placements WHERE order_id = ?::uuid", Long.class,
                maximizer.path("orderId").asString())).isZero();
    }

    @Test
    void aLostWebhookIsReconciledByTheJobAndALateOneChangesNothing() {
        UUID seller = UUID.randomUUID();
        JsonNode checkout = checkout(seller, "LISTING_5");
        String gatewayOrderId = checkout.path("gateway").path("gatewayOrderId").asString();
        String paymentId = "pay_" + shortId();
        RAZORPAY.pay(gatewayOrderId, paymentId, 99_900, "INR");

        await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(500)).untilAsserted(() -> {
            reconciliation.run();
            assertThat(status(checkout, seller)).isEqualTo("PAID");
        });
        assertThat(entitlement(seller)).isEqualTo("LISTING_5");
        assertThat(notices(seller, "billing.receipt")).isEqualTo(1);

        // The webhook turns up after all.
        String body = captured(gatewayOrderId, paymentId, 99_900, "INR");
        assertThat(webhook(body, sign(body), "evt_" + shortId()).getBody().path("fulfilled").asBoolean()).isFalse();
        reconciliation.run();
        assertThat(outbox(EventTypes.ORDER_PAID, seller)).isEqualTo(1);
    }

    @Test
    void confirmChecksTheCheckoutSignatureAndThenAsksRazorpay() {
        UUID seller = UUID.randomUUID();
        JsonNode checkout = checkout(seller, "LISTING_5");
        String orderId = checkout.path("orderId").asString();
        String gatewayOrderId = checkout.path("gateway").path("gatewayOrderId").asString();
        String paymentId = "pay_" + shortId();

        var forged = post("/api/v1/orders/" + orderId + "/confirm", seller, Map.of("gatewayOrderId", gatewayOrderId,
                "gatewayPaymentId", paymentId, "signature", hmac(gatewayOrderId + "|" + paymentId, WEBHOOK_SECRET)));
        assertThat(forged.getStatusCode().value()).isEqualTo(400);
        assertThat(forged.getBody().path("code").asString()).isEqualTo("invalid_signature");
        String otherOrder = hmac("order_other|" + paymentId, KEY_SECRET);
        assertThat(post("/api/v1/orders/" + orderId + "/confirm", seller, Map.of("gatewayOrderId", "order_other",
                "gatewayPaymentId", paymentId, "signature", otherOrder)).getStatusCode().value()).isEqualTo(400);

        // A genuine signature but no captured payment yet: the client's word is not enough.
        String genuine = hmac(gatewayOrderId + "|" + paymentId, KEY_SECRET);
        var early = post("/api/v1/orders/" + orderId + "/confirm", seller, Map.of("gatewayOrderId", gatewayOrderId,
                "gatewayPaymentId", paymentId, "signature", genuine));
        assertThat(early.getStatusCode().value()).isEqualTo(200);
        assertThat(early.getBody().path("status").asString()).isEqualTo("PENDING");

        RAZORPAY.pay(gatewayOrderId, paymentId, 99_900, "INR");
        var confirmed = post("/api/v1/orders/" + orderId + "/confirm", seller, Map.of("gatewayOrderId",
                gatewayOrderId, "gatewayPaymentId", paymentId, "signature", genuine));
        assertThat(confirmed.getBody().path("status").asString()).isEqualTo("PAID");
        assertThat(entitlement(seller)).isEqualTo("LISTING_5");

        // Someone else's order is not found.
        assertThat(post("/api/v1/orders/" + orderId + "/confirm", UUID.randomUUID(), Map.of("gatewayOrderId",
                gatewayOrderId, "gatewayPaymentId", paymentId, "signature", genuine)).getStatusCode().value())
                .isEqualTo(404);
    }

    @Test
    void razorpayDownAtCheckoutLeavesNoOrderAndNoSecretIsLogged(CapturedOutput output) {
        UUID seller = UUID.randomUUID();
        RAZORPAY.failOrders = true;
        var refused = post("/api/v1/checkout", seller, Map.of("packageCode", "LISTING_5"));
        assertThat(refused.getStatusCode().value()).isEqualTo(503);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM orders WHERE user_id = ?", Long.class, seller)).isZero();
        RAZORPAY.failOrders = false;

        // A full purchase and a refund, then the log is read for any secret.
        aCancelledBoostFreesNothingItHeldAndALateCaptureIsRefundedOnce();
        String basic = Base64.getEncoder().encodeToString((KEY_ID + ":" + KEY_SECRET)
                .getBytes(StandardCharsets.UTF_8));
        assertThat(output.getAll()).doesNotContain(KEY_SECRET).doesNotContain(WEBHOOK_SECRET).doesNotContain(basic);
    }

    // -- helpers -----------------------------------------------------------------

    private JsonNode checkout(UUID user, String packageCode) {
        return checkout(user, Map.of("packageCode", packageCode));
    }

    private JsonNode checkout(UUID user, Map<String, ?> body) {
        var response = post("/api/v1/checkout", user, body);
        assertThat(response.getStatusCode().value()).as("checkout: %s", response.getBody()).isEqualTo(201);
        return response.getBody();
    }

    private ResponseEntity<JsonNode> post(String path, UUID user, Map<String, ?> body) {
        return post(path, user, Role.OWNER, body);
    }

    private ResponseEntity<JsonNode> post(String path, UUID user, Role role, Map<String, ?> body) {
        return http.post().uri(path)
                .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.user(user, role)))
                .contentType(MediaType.APPLICATION_JSON).body(body)
                .retrieve().toEntity(JsonNode.class);
    }

    private ResponseEntity<JsonNode> get(String path, UUID user) {
        return http.get().uri(path)
                .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.user(user, Role.OWNER)))
                .retrieve().toEntity(JsonNode.class);
    }

    private static String admin() {
        return TestTokens.bearer(TestTokens.user(UUID.randomUUID(), Role.ADMIN));
    }

    private JsonNode runOrderExpiry() {
        var response = http.post().uri("/api/v1/admin/billing/jobs/order-expiry/run")
                .header(HttpHeaders.AUTHORIZATION, admin()).retrieve().toEntity(JsonNode.class);
        assertThat(response.getStatusCode().value()).isEqualTo(202);
        return response.getBody();
    }

    private JsonNode order(JsonNode checkout, UUID user) {
        return get("/api/v1/orders/" + checkout.path("orderId").asString(), user).getBody();
    }

    private String status(JsonNode checkout, UUID user) {
        return order(checkout, user).path("status").asString();
    }

    private String entitlement(UUID user) {
        return get("/api/v1/me/entitlements", user).getBody().path("packageCode").asString();
    }

    private int freeSlots(String packageCode, String city, String surface) {
        var packages = http.get().uri(b -> b.path("/api/v1/packages").queryParam("scope", citySlug(city)).build())
                .retrieve().toEntity(JsonNode.class).getBody();
        for (JsonNode p : packages) {
            if (packageCode.equals(p.path("code").asString())) {
                return p.path("freeSlots").path(surface).asInt();
            }
        }
        throw new AssertionError(packageCode + " not on sale");
    }

    /** The scope the order books: the listing's own city slug (BE2-14). */
    private static String citySlug(String city) {
        return com.nivas.common.Slugs.slugify(city);
    }

    private long couponUses(String code) {
        return jdbc.queryForObject("SELECT redeemed_count FROM coupons WHERE code = ?", Long.class, code);
    }

    private long outbox(String type, UUID user) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE event_type = ? AND aggregate_id = ?",
                Long.class, type, user.toString());
    }

    /** How many times the buyer was told, counted on IN_APP; EMAIL must match it (B2-W2-5). */
    private long notices(UUID user, String template) {
        List<String> channels = noticeChannels(user, template);
        long inApp = channels.stream().filter("IN_APP"::equals).count();
        assertThat(channels.stream().filter("EMAIL"::equals).count()).as("EMAIL %s: %s", template, channels)
                .isEqualTo(inApp);
        assertThat(channels).as("channels of %s", template).containsOnly("IN_APP", "EMAIL");
        return inApp;
    }

    private List<String> noticeChannels(UUID user, String template) {
        return jdbc.queryForList("""
                SELECT payload::jsonb #>> '{payload,channel}' FROM outbox_events
                WHERE event_type = ? AND aggregate_id = ? AND payload::jsonb #>> '{payload,template}' = ?
                """, String.class, EventTypes.NOTIFICATION_REQUESTED, user.toString(), template);
    }

    private ResponseEntity<JsonNode> webhook(String body, String signature, String eventId) {
        return http.post().uri("/api/v1/payments/webhook").contentType(MediaType.APPLICATION_JSON)
                .header("X-Razorpay-Signature", signature)
                .header("X-Razorpay-Event-Id", eventId)
                .body(body).retrieve().toEntity(JsonNode.class);
    }

    private static String captured(String gatewayOrderId, String paymentId, long amountPaise, String currency) {
        return """
                {"entity":"event","account_id":"acc_IT","event":"payment.captured","contains":["payment"],\
                "payload":{"payment":{"entity":{"id":"%s","entity":"payment","amount":%d,"currency":"%s",\
                "status":"captured","order_id":"%s","method":"upi"}}},"created_at":%d}"""
                .formatted(paymentId, amountPaise, currency, gatewayOrderId, Instant.now().getEpochSecond());
    }

    private static String failed(String gatewayOrderId) {
        return """
                {"entity":"event","event":"payment.failed","contains":["payment"],"payload":{"payment":{"entity":\
                {"id":"pay_%s","entity":"payment","amount":99900,"currency":"INR","status":"failed",\
                "order_id":"%s","error_code":"BAD_REQUEST_ERROR","error_reason":"payment_declined"}}}}"""
                .formatted(shortId(), gatewayOrderId);
    }

    private long placementCount(String orderId) {
        return jdbc.queryForObject("SELECT count(*) FROM placements WHERE order_id = ?::uuid", Long.class, orderId);
    }

    private static String orderPaid(String gatewayOrderId, String paymentId, long amountPaise) {
        return """
                {"entity":"event","account_id":"acc_IT","event":"order.paid","contains":["payment","order"],\
                "payload":{"payment":{"entity":{"id":"%s","entity":"payment","amount":%d,"currency":"INR",\
                "status":"captured","order_id":"%s"}},"order":{"entity":{"id":"%s","entity":"order",\
                "amount":%d,"amount_paid":%d,"status":"paid"}}},"created_at":%d}"""
                .formatted(paymentId, amountPaise, gatewayOrderId, gatewayOrderId, amountPaise, amountPaise,
                        Instant.now().getEpochSecond());
    }

    private static String sign(String body) {
        return hmac(body, WEBHOOK_SECRET);
    }

    private static String hmac(String data, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String shortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 14);
    }

    private void publishListing(UUID id, UUID owner, String city) {
        publishListing(id, owner, city, 1, PropertyStatus.ACTIVE);
    }

    private void publishListing(UUID id, UUID owner, String city, long version, PropertyStatus status) {
        Instant now = Instant.now();
        ListingSnapshot snapshot = new ListingSnapshot(id, version, owner, status,
                "A test home", null, null, null, null, null, null, null, List.of(),
                null, null, null, null, null, null, null, null,
                new BigDecimal("5000000"), null, null, null, null, false,
                null, "test-locality", "Test Locality", city, "Karnataka", null, null, null, null,
                null, false, 0, 0, null, 0,
                null, now, null, now, now);
        String message = codec.write(codec.envelope(EventTypes.LISTING_CHANGED, id.toString(), version, snapshot));
        kafka.send(Topics.LISTING, id.toString(), message).join();
        await().atMost(Duration.ofSeconds(30)).until(() -> jdbc.query("SELECT status FROM listing_ref WHERE id = ?",
                rs -> rs.next() ? rs.getString(1) : null, id) != null);
    }

    /**
     * Razorpay's Orders, Payments and Refunds API as far as the adapter uses
     * it. Every call must carry the test key's Basic auth.
     */
    static final class RazorpayStandIn {

        final HttpServer server;
        final ObjectMapper json = new ObjectMapper();
        final Map<String, JsonNode> orders = new ConcurrentHashMap<>();
        final Map<String, List<Map<String, Object>>> payments = new ConcurrentHashMap<>();
        final Map<String, List<JsonNode>> refunds = new ConcurrentHashMap<>();
        final Map<String, AtomicInteger> refundCalls = new ConcurrentHashMap<>();
        final AtomicInteger ordersCreated = new AtomicInteger();
        volatile boolean failOrders;

        private RazorpayStandIn(HttpServer server) {
            this.server = server;
        }

        static RazorpayStandIn start() {
            try {
                HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                RazorpayStandIn standIn = new RazorpayStandIn(server);
                server.createContext("/v1/", standIn::handle);
                server.start();
                return standIn;
            } catch (IOException ex) {
                throw new IllegalStateException(ex);
            }
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        void pay(String gatewayOrderId, String paymentId, long amountPaise, String currency) {
            payments.computeIfAbsent(gatewayOrderId, k -> new CopyOnWriteArrayList<>()).add(Map.of(
                    "id", paymentId, "entity", "payment", "amount", amountPaise, "currency", currency,
                    "status", "captured", "order_id", gatewayOrderId));
        }

        int refundCalls(String paymentId) {
            AtomicInteger calls = refundCalls.get(paymentId);
            return calls == null ? 0 : calls.get();
        }

        static String paymentIdIn(String webhookBody) {
            int at = webhookBody.indexOf("\"id\":\"pay_") + 6;
            return webhookBody.substring(at, webhookBody.indexOf('"', at));
        }

        private void handle(HttpExchange exchange) throws IOException {
            try (exchange) {
                String expected = "Basic " + Base64.getEncoder().encodeToString(
                        (KEY_ID + ":" + KEY_SECRET).getBytes(StandardCharsets.UTF_8));
                if (!expected.equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    respond(exchange, 401, Map.of("error", Map.of("code", "BAD_REQUEST_ERROR",
                            "description", "Authentication failed")));
                    return;
                }
                String method = exchange.getRequestMethod();
                String[] path = exchange.getRequestURI().getPath().split("/");
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                // /v1/orders
                if ("POST".equals(method) && path.length == 3 && "orders".equals(path[2])) {
                    if (failOrders) {
                        respond(exchange, 500, Map.of("error", Map.of("code", "SERVER_ERROR")));
                        return;
                    }
                    JsonNode request = json.readTree(body);
                    String id = "order_" + shortId();
                    orders.put(id, request);
                    ordersCreated.incrementAndGet();
                    respond(exchange, 200, Map.of("id", id, "entity", "order", "amount",
                            request.path("amount").asLong(), "currency", request.path("currency").asString(),
                            "receipt", request.path("receipt").asString(), "status", "created"));
                    return;
                }
                // /v1/orders/{id}/payments
                if ("GET".equals(method) && path.length == 5 && "orders".equals(path[2])
                        && "payments".equals(path[4])) {
                    respond(exchange, 200, Map.of("entity", "collection", "items",
                            payments.getOrDefault(path[3], List.of())));
                    return;
                }
                // /v1/payments/{id}/refunds
                if ("GET".equals(method) && path.length == 5 && "payments".equals(path[2])
                        && "refunds".equals(path[4])) {
                    respond(exchange, 200, Map.of("entity", "collection", "items",
                            refunds.getOrDefault(path[3], List.of())));
                    return;
                }
                // /v1/payments/{id}/refund
                if ("POST".equals(method) && path.length == 5 && "payments".equals(path[2])
                        && "refund".equals(path[4])) {
                    refundCalls.computeIfAbsent(path[3], k -> new AtomicInteger()).incrementAndGet();
                    JsonNode request = json.readTree(body);
                    String id = "rfnd_" + shortId();
                    JsonNode refund = json.valueToTree(Map.of("id", id, "entity", "refund", "payment_id", path[3],
                            "amount", request.path("amount").asLong(), "notes", request.path("notes")));
                    refunds.computeIfAbsent(path[3], k -> new ArrayList<>()).add(refund);
                    respond(exchange, 200, refund);
                    return;
                }
                respond(exchange, 404, Map.of("error", Map.of("code", "BAD_REQUEST_ERROR")));
            }
        }

        private void respond(HttpExchange exchange, int status, Object body) throws IOException {
            byte[] bytes = json.writeValueAsBytes(body);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
