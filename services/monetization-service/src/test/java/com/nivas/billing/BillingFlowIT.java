package com.nivas.billing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.LongStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.RestClient;

import com.nivas.billing.gateway.MockPaymentGateway;
import com.nivas.billing.lifecycle.BillingExpiryJob;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.identity.Role;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.messaging.EventCodec;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The purchase flow end to end against real Postgres and Kafka: checkout over
 * HTTP, a signed mock webhook, and what lands in the outbox.
 *
 * <p>Asserts on {@code outbox_events} rather than on a Kafka consumer because
 * the outbox row is the contract this service controls; that the relay then
 * publishes it is checked once, by waiting for PUBLISHED.
 */
@RequiresDocker
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({ Containers.Postgres.class, Containers.Kafka.class })
class BillingFlowIT {

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    MockPaymentGateway gateway;

    @Autowired
    KafkaTemplate<String, String> kafka;

    @Autowired
    EventCodec codec;

    @Autowired
    BillingExpiryJob expiryJob;

    @Autowired
    com.nivas.placement.PlacementService placementService;

    RestClient http;

    @BeforeEach
    void setUp() {
        http = RestClient.builder()
                .baseUrl("http://localhost:" + port)
                // Status codes are asserted, not thrown.
                .defaultStatusHandler(status -> true, (request, response) -> {
                })
                .build();
    }

    // -- the happy path ------------------------------------------------------

    @Test
    void paidListingPackRecordsOrderPaidEntitlementAndReceiptAndIssuesAnInvoice() {
        UUID seller = UUID.randomUUID();

        // Buyer in another state: the invoice must carry IGST, not CGST + SGST.
        JsonNode checkout = checkout(seller, Map.of("packageCode", "LISTING_5", "buyerState", "Maharashtra"));
        UUID orderId = UUID.fromString(checkout.path("orderId").asString());
        assertThat(checkout.path("amountPaise").asLong()).isEqualTo(99_900);

        JsonNode paid = pay(checkout.path("gatewayOrderId").asString(), "evt_" + orderId);
        assertThat(paid.path("fulfilled").asBoolean()).isTrue();

        // Outbox: order-paid, entitlement-changed and the receipt request, all
        // committed with the payment.
        JsonNode orderPaid = singleOutboxPayload(EventTypes.ORDER_PAID, seller);
        assertThat(orderPaid.path("orderId").asString()).isEqualTo(orderId.toString());
        assertThat(orderPaid.path("packageCode").asString()).isEqualTo("LISTING_5");
        assertThat(new BigDecimal(orderPaid.path("amount").asString())).isEqualByComparingTo("999.00");

        JsonNode entitlement = singleOutboxPayload(EventTypes.ENTITLEMENT_CHANGED, seller);
        assertThat(entitlement.path("packageCode").asString()).isEqualTo("LISTING_5");
        assertThat(entitlement.path("listingLimit").asInt()).isEqualTo(5);
        // DEC-05: a paid plan no longer buys a "verified" badge.
        assertThat(entitlement.path("autoVerify").isBoolean()).isTrue();
        assertThat(entitlement.path("autoVerify").asBoolean()).isFalse();
        assertThat(entitlement.path("validUntil").isNull()).isFalse();

        JsonNode receipt = singleNotice(seller, "IN_APP");
        assertThat(receipt.path("template").asString()).isEqualTo("billing.receipt");
        assertThat(receipt.path("recipientId").asString()).isEqualTo(seller.toString());
        // Emailed too (B2-W2-5): the same receipt on EMAIL, under its own key.
        JsonNode emailed = singleNotice(seller, "EMAIL");
        assertThat(emailed.path("template").asString()).isEqualTo("billing.receipt");
        assertThat(emailed.path("dedupeKey").asString()).isEqualTo(receipt.path("dedupeKey").asString() + ":email");
        assertThat(emailed.path("params")).isEqualTo(receipt.path("params"));
        // PM-SELLER-06: the receipt names the invoice, not the order id, and gives the amount in paise.
        assertThat(receipt.path("params").path("invoiceNumber").asString()).matches("NIV/\\d{4}-\\d{2}/\\d{6}");
        assertThat(receipt.path("params").path("amountPaise").asString()).isEqualTo("99900");
        assertThat(outboxTopic(EventTypes.NOTIFICATION_REQUESTED, seller)).isEqualTo(Topics.NOTIFICATION);
        assertThat(outboxTopic(EventTypes.ORDER_PAID, seller)).isEqualTo(Topics.BILLING);

        // The invoice: numbered, and the GST lines add back up to the total.
        JsonNode invoice = get("/api/v1/orders/" + orderId + "/invoice", seller).getBody();
        assertThat(invoice.path("invoiceNumber").asString()).matches("NIV/\\d{4}-\\d{2}/\\d{6}");
        assertThat(receipt.path("params").path("invoiceNumber").asString())
                .isEqualTo(invoice.path("invoiceNumber").asString());
        assertThat(invoice.path("supplyType").asString()).isEqualTo("INTER");
        assertThat(invoice.path("cgstPaise").asLong()).isZero();
        assertThat(invoice.path("igstPaise").asLong()).isEqualTo(15_239);
        assertThat(invoice.path("taxablePaise").asLong() + invoice.path("igstPaise").asLong())
                .isEqualTo(invoice.path("totalPaise").asLong())
                .isEqualTo(99_900);
        assertThat(receipt.path("params").path("invoiceNumber").asString())
                .isEqualTo(invoice.path("invoiceNumber").asString());
        // BE2-21: the checkout's state is the place of supply, as a GST state code; the receipt links the PDF.
        assertThat(invoice.path("placeOfSupplyCode").asString()).isEqualTo("27");
        assertThat(invoice.path("sellerStateCode").asString()).isEqualTo("29");
        assertThat(receipt.path("params").path("invoicePdfUrl").asString())
                .isEqualTo("/api/v1/orders/" + orderId + "/invoice.pdf");

        JsonNode entitlements = get("/api/v1/me/entitlements", seller).getBody();
        assertThat(entitlements.path("packageCode").asString()).isEqualTo("LISTING_5");
        assertThat(entitlements.path("listingsAllowed").asInt()).isEqualTo(5);

        // A redelivered webhook is a no-op: no second fulfilment, no second event.
        assertThat(pay(checkout.path("gatewayOrderId").asString(), "evt_" + orderId)
                .path("fulfilled").asBoolean()).isFalse();
        assertThat(outboxCount(EventTypes.ORDER_PAID, seller)).isEqualTo(1);

        // And the relay really does get it onto Kafka.
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM outbox_events
                WHERE aggregate_id = ? AND event_type = ? AND status = 'PUBLISHED'
                """, Long.class, seller.toString(), EventTypes.ORDER_PAID)).isEqualTo(1));
    }

    // -- the launch catalogue (BE2-07, DEC-05, DEC-12) -------------------------

    @Test
    void theLaunchCatalogueSellsNoVerifiedBadgeAndDeactivatesNothing() {
        // Every package, on sale or gated: none grants a badge, none promises one.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM packages WHERE auto_verify", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM packages WHERE description ~* 'verif'", Long.class))
                .isZero();
        // Sale is controlled by the delivery gate, never by deactivating a package.
        assertThat(jdbc.queryForList("SELECT code FROM packages WHERE NOT active", String.class)).isEmpty();
        assertThat(jdbc.queryForList("SELECT code FROM packages", String.class)).contains(
                "FREE_LISTING", "LISTING_5", "LISTING_25", "BOOST_SEARCH", "BOOST_CITY_HOME",
                "AUDIENCE_MAXIMIZER", "BOOST_LOCALITY", "CONQUEST", "SEARCH_SPOTLIGHT", "ALERT_SPONSOR");

        JsonNode packages = http.get().uri("/api/v1/packages").retrieve().toEntity(JsonNode.class).getBody();
        assertThat(packages.isArray()).isTrue();
        assertThat(packages.size()).isPositive();
        packages.forEach(p -> {
            assertThat(p.path("autoVerify").asBoolean()).as("%s autoVerify", p.path("code")).isFalse();
            assertThat(p.path("description").asString().toLowerCase()).as("%s copy", p.path("code"))
                    .doesNotContain("verif");
        });

        // And the database refuses to bring the badge back.
        assertThat(catchThrowable(() -> jdbc.update(
                "UPDATE packages SET auto_verify = true WHERE code = 'LISTING_5'")))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(catchThrowable(() -> jdbc.update(
                "UPDATE packages SET description = 'Comes with a Verified badge' WHERE code = 'LISTING_5'")))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void anUnpaidOrderHasNoInvoice() {
        UUID seller = UUID.randomUUID();
        JsonNode checkout = checkout(seller, Map.of("packageCode", "LISTING_5"));

        var response = get("/api/v1/orders/" + checkout.path("orderId").asString() + "/invoice", seller);
        assertThat(response.getStatusCode().value()).isEqualTo(404);
    }

    // -- placements and the listing replica ----------------------------------

    @Test
    void aBoostIsServedWhileItsListingIsActiveAndHiddenOnceItIsNot() {
        UUID seller = UUID.randomUUID();
        UUID listing = UUID.randomUUID();
        String city = "Testpur-" + UUID.randomUUID().toString().substring(0, 8);

        publishListing(listing, seller, 1, PropertyStatus.ACTIVE, city);
        await().atMost(Duration.ofSeconds(30)).until(() -> listingStatus(listing) != null);

        JsonNode checkout = checkout(seller,
                Map.of("packageCode", "BOOST_CITY_HOME", "propertyId", listing.toString()));
        assertThat(pay(checkout.path("gatewayOrderId").asString(), "evt_" + UUID.randomUUID())
                .path("fulfilled").asBoolean()).isTrue();

        // Display-cased city in, same partition out: scope keys are normalised.
        JsonNode live = internalLive("CITY_HOME_FEATURED", city.toUpperCase());
        assertThat(live.path("listingIds").toString()).contains(listing.toString());
        assertThat(live.path("takenOver").asBoolean()).isFalse();

        // A boost on a placement order emits no entitlement change.
        assertThat(outboxCount(EventTypes.ENTITLEMENT_CHANGED, seller)).isZero();
        assertThat(outboxCount(EventTypes.ORDER_PAID, seller)).isEqualTo(1);

        // The seller marks it sold: the placement is released and not served (BE2-04).
        publishListing(listing, seller, 2, PropertyStatus.SOLD, city);
        await().atMost(Duration.ofSeconds(30)).until(() -> "SOLD".equals(listingStatus(listing)));
        assertThat(internalLive("CITY_HOME_FEATURED", city).path("listingIds").toString())
                .doesNotContain(listing.toString());
    }

    /**
     * BE2-04 (UAT-171): a listing that stops being live gives its slot back at
     * once, and the order shows the release and a credit note for the days not
     * delivered. A later snapshot does not credit it twice.
     */
    @Test
    void aClosedListingGivesItsSlotBackWithACreditNote() {
        UUID seller = UUID.randomUUID();
        UUID listing = UUID.randomUUID();
        String city = "Releasepur-" + UUID.randomUUID().toString().substring(0, 8);
        String scope = com.nivas.common.Slugs.slugify(city);
        publishListing(listing, seller, 1, PropertyStatus.ACTIVE, city);
        await().atMost(Duration.ofSeconds(30)).until(() -> listingStatus(listing) != null);
        int freeBefore = freeFeatured(scope);

        JsonNode checkout = checkout(seller,
                Map.of("packageCode", "BOOST_CITY_HOME", "propertyId", listing.toString()));
        pay(checkout.path("gatewayOrderId").asString(), "evt_" + UUID.randomUUID());
        String orderPath = "/api/v1/orders/" + checkout.path("orderId").asString();
        assertThat(freeFeatured(scope)).isEqualTo(freeBefore - 1);
        JsonNode paid = get(orderPath, seller).getBody();
        assertThat(paid.path("placements")).hasSize(1);
        assertThat(paid.path("placements").get(0).path("status").asString()).isEqualTo("LIVE");
        assertThat(paid.path("placements").get(0).path("scopeKey").asString()).isEqualTo(scope);
        assertThat(paid.path("placements").get(0).path("scopeName").asString()).isEqualTo(city);
        assertThat(paid.path("creditNotes")).isEmpty();

        publishListing(listing, seller, 2, PropertyStatus.ARCHIVED, city);
        await().atMost(Duration.ofSeconds(2)).pollInterval(Duration.ofMillis(100))
                .until(() -> freeFeatured(scope) == freeBefore);

        JsonNode released = get(orderPath, seller).getBody();
        JsonNode placement = released.path("placements").get(0);
        String today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Kolkata")).toString();
        assertThat(placement.path("status").asString()).isEqualTo("RELEASED");
        assertThat(placement.path("releasedOn").asString()).isEqualTo(today);
        assertThat(placement.path("releaseReason").asString()).isEqualTo("LISTING_CLOSED");
        assertThat(released.path("creditNotes")).hasSize(1);
        JsonNode note = released.path("creditNotes").get(0);
        assertThat(note.path("number").asString()).startsWith("NIVCN/");
        assertThat(note.path("placementId").asString()).isEqualTo(placement.path("placementId").asString());
        assertThat(note.path("reason").asString()).isEqualTo("LISTING_CLOSED");
        // It started today, so none of it was delivered: the whole amount comes back.
        assertThat(note.path("daysUnused").asInt()).isEqualTo(note.path("daysBooked").asInt());
        assertThat(note.path("totalPaise").asLong()).isEqualTo(released.path("amountPaise").asLong());
        assertThat(note.path("amount").decimalValue())
                .isEqualByComparingTo(java.math.BigDecimal.valueOf(note.path("totalPaise").asLong(), 2));
        assertThat(note.path("taxablePaise").asLong() + note.path("cgstPaise").asLong()
                + note.path("sgstPaise").asLong() + note.path("igstPaise").asLong())
                .isEqualTo(note.path("totalPaise").asLong());
        assertThat(note.path("invoiceNumber").asString()).isNotBlank();

        // Sold after archiving, and a redelivery: still one release, one credit note.
        publishListing(listing, seller, 3, PropertyStatus.SOLD, city);
        await().atMost(Duration.ofSeconds(30)).until(() -> "SOLD".equals(listingStatus(listing)));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM credit_notes WHERE order_id = ?::uuid", Long.class,
                checkout.path("orderId").asString())).isEqualTo(1);
        assertThat(internalLive("CITY_HOME_FEATURED", scope).path("listingIds").toString())
                .doesNotContain(listing.toString());
    }

    /** BE2-04 (UAT-238): an admin cancel releases one placement; only an admin may. */
    /** §A5.0: readiness says whether payments are on, and nothing about the gateway. */
    @Test
    void readinessShowsPaymentsWithoutTheGateway() {
        var response = http.get().uri("/actuator/health/readiness").retrieve().toEntity(JsonNode.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        JsonNode payments = response.getBody().path("components").path("payments");
        // The test profile turns paid plans on with the mock gateway.
        assertThat(payments.path("details").path("payments").asString()).isEqualTo("enabled");
        assertThat(response.getBody().toString()).doesNotContain("mock").doesNotContain("secret")
                .doesNotContain("webhook");
    }

    @Test
    void anAdminCancelGivesTheSlotBack() {
        UUID seller = UUID.randomUUID();
        UUID listing = UUID.randomUUID();
        String city = "Cancelpur-" + UUID.randomUUID().toString().substring(0, 8);
        String scope = com.nivas.common.Slugs.slugify(city);
        publishListing(listing, seller, 1, PropertyStatus.ACTIVE, city);
        await().atMost(Duration.ofSeconds(30)).until(() -> listingStatus(listing) != null);
        int freeBefore = freeFeatured(scope);
        JsonNode checkout = checkout(seller,
                Map.of("packageCode", "BOOST_CITY_HOME", "propertyId", listing.toString()));
        pay(checkout.path("gatewayOrderId").asString(), "evt_" + UUID.randomUUID());
        String orderPath = "/api/v1/orders/" + checkout.path("orderId").asString();
        String placementId = get(orderPath, seller).getBody().path("placements").get(0).path("placementId")
                .asString();
        String cancel = "/api/v1/admin/placements/" + placementId + "/cancel";

        assertThat(post(cancel, seller, Role.OWNER, Map.of()).getStatusCode().value()).isEqualTo(403);
        assertThat(freeFeatured(scope)).isEqualTo(freeBefore - 1);

        UUID admin = UUID.randomUUID();
        assertThat(post(cancel, admin, Role.ADMIN, Map.of("reason", "x".repeat(501))).getStatusCode().value())
                .isEqualTo(400);
        // The reason is required (DEC-92 f): no body, an empty body or a blank reason is refused.
        assertThat(http.post().uri(cancel)
                .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.user(admin, Role.ADMIN)))
                .retrieve().toEntity(JsonNode.class).getStatusCode().value()).isEqualTo(400);
        assertThat(post(cancel, admin, Role.ADMIN, Map.of()).getStatusCode().value()).isEqualTo(400);
        assertThat(post(cancel, admin, Role.ADMIN, Map.of("reason", "   ")).getStatusCode().value()).isEqualTo(400);
        assertThat(freeFeatured(scope)).isEqualTo(freeBefore - 1);
        assertThat(post(cancel, admin, Role.ADMIN, Map.of("reason", "Seller asked to stop the boost"))
                .getStatusCode().value()).isEqualTo(204);
        assertThat(freeFeatured(scope)).isEqualTo(freeBefore);
        JsonNode order = get(orderPath, seller).getBody();
        assertThat(order.path("placements").get(0).path("status").asString()).isEqualTo("RELEASED");
        assertThat(order.path("placements").get(0).path("releaseReason").asString()).isEqualTo("ADMIN_CANCELLED");
        assertThat(order.path("creditNotes")).hasSize(1);
        assertThat(order.path("creditNotes").get(0).path("reason").asString()).isEqualTo("ADMIN_CANCELLED");
        // Who did it, and why, with what it issued (review B2-W2-6).
        Map<String, Object> audit = jdbc.queryForMap(
                "SELECT actor_id, action, order_id, credit_note_id, reason FROM admin_audit WHERE placement_id = ?",
                UUID.fromString(placementId));
        assertThat(audit.get("actor_id")).isEqualTo(admin);
        assertThat(audit.get("action")).isEqualTo("PLACEMENT_CANCELLED");
        assertThat(audit.get("order_id").toString()).isEqualTo(checkout.path("orderId").asString());
        assertThat(audit.get("credit_note_id").toString())
                .isEqualTo(order.path("creditNotes").get(0).path("id").asString());
        assertThat(audit.get("reason")).isEqualTo("Seller asked to stop the boost");
        assertThat(internalLive("CITY_HOME_FEATURED", scope).path("listingIds").toString())
                .doesNotContain(listing.toString());

        // Again: nothing more happens, and nothing more is audited. Unknown: 404.
        assertThat(post(cancel, admin, Role.ADMIN, Map.of("reason", "teardown again")).getStatusCode().value())
                .isEqualTo(204);
        assertThat(get(orderPath, seller).getBody().path("creditNotes")).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM admin_audit WHERE placement_id = ?", Long.class,
                UUID.fromString(placementId))).isEqualTo(1);
        assertThat(post("/api/v1/admin/placements/" + UUID.randomUUID() + "/cancel", admin, Role.ADMIN,
                Map.of("reason", "no such placement")).getStatusCode().value()).isEqualTo(404);
    }

    // -- review holds pause placements (DEC-96, amends DEC-55) --------------

    /** A paid city boost on a live listing, as the tests below start from. */
    private record Boosted(UUID seller, UUID listing, String city, String scope, String orderPath,
            String placementId, int freeBefore) {
    }

    private Boosted boosted(String cityPrefix) {
        UUID seller = UUID.randomUUID();
        UUID listing = UUID.randomUUID();
        String city = cityPrefix + "-" + UUID.randomUUID().toString().substring(0, 8);
        String scope = com.nivas.common.Slugs.slugify(city);
        publishListing(listing, seller, 1, PropertyStatus.ACTIVE, city);
        await().atMost(Duration.ofSeconds(30)).until(() -> listingStatus(listing) != null);
        int freeBefore = freeFeatured(scope);
        JsonNode checkout = checkout(seller,
                Map.of("packageCode", "BOOST_CITY_HOME", "propertyId", listing.toString()));
        pay(checkout.path("gatewayOrderId").asString(), "evt_" + UUID.randomUUID());
        String orderPath = "/api/v1/orders/" + checkout.path("orderId").asString();
        String placementId = get(orderPath, seller).getBody().path("placements").get(0).path("placementId")
                .asString();
        return new Boosted(seller, listing, city, scope, orderPath, placementId, freeBefore);
    }

    /** Publishes a status and waits for the replica to apply it. */
    private void listingBecomes(Boosted b, long version, PropertyStatus status) {
        publishListing(b.listing(), b.seller(), version, status, b.city());
        await().atMost(Duration.ofSeconds(30)).until(() -> status.name().equals(listingStatus(b.listing())));
    }

    /** Moves the booking and its hold {@code days} earlier, as if the hold began that long ago. */
    private void backdate(Boosted b, int days) {
        jdbc.update("""
                UPDATE placements SET starts_on = starts_on - ?, ends_on = ends_on - ?,
                    paused_from = paused_from - ?
                WHERE id = ?::uuid""", days, days, days, b.placementId());
    }

    private Map<String, Object> placementRow(Boosted b) {
        return jdbc.queryForMap("SELECT status, paused_from, ends_on FROM placements WHERE id = ?::uuid",
                b.placementId());
    }

    private static java.time.LocalDate istToday() {
        return java.time.LocalDate.now(java.time.ZoneId.of("Asia/Kolkata"));
    }

    @Test
    void aReviewHoldPausesThePlacementButKeepsItsSlot() {
        Boosted b = boosted("Holdpur");
        listingBecomes(b, 2, PropertyStatus.PENDING_REVIEW);

        Map<String, Object> row = placementRow(b);
        assertThat(row.get("status")).isEqualTo("ACTIVE");
        assertThat(row.get("paused_from").toString()).isEqualTo(istToday().toString());
        // Still holding its slot: another buyer cannot have it.
        assertThat(freeFeatured(b.scope())).isEqualTo(b.freeBefore() - 1);
        // Not delivered, nothing credited yet; the order read shows the pause.
        assertThat(internalLive("CITY_HOME_FEATURED", b.scope()).path("listingIds").toString())
                .doesNotContain(b.listing().toString());
        JsonNode order = get(b.orderPath(), b.seller()).getBody();
        assertThat(order.path("placements").get(0).path("status").asString()).isEqualTo("LIVE");
        assertThat(order.path("placements").get(0).path("pausedFrom").asString())
                .isEqualTo(istToday().toString());
        assertThat(order.path("creditNotes")).isEmpty();
    }

    @Test
    void aRestoreResumesTheSameBookingAndCreditsTheHeldDays() {
        Boosted b = boosted("Restorepur");
        listingBecomes(b, 2, PropertyStatus.PENDING_REVIEW);
        backdate(b, 2);
        Object endsOn = placementRow(b).get("ends_on");

        listingBecomes(b, 3, PropertyStatus.ACTIVE);

        Map<String, Object> row = placementRow(b);
        assertThat(row.get("status")).isEqualTo("ACTIVE");
        assertThat(row.get("paused_from")).isNull();
        assertThat(row.get("ends_on")).isEqualTo(endsOn);
        assertThat(internalLive("CITY_HOME_FEATURED", b.scope()).path("listingIds").toString())
                .contains(b.listing().toString());
        JsonNode order = get(b.orderPath(), b.seller()).getBody();
        assertThat(order.path("placements").get(0).path("pausedFrom").isNull()).isTrue();
        assertThat(order.path("creditNotes")).hasSize(1);
        JsonNode note = order.path("creditNotes").get(0);
        assertThat(note.path("reason").asString()).isEqualTo("REVIEW_HOLD");
        assertThat(note.path("daysUnused").asInt()).isEqualTo(2);
        assertThat(note.path("daysBooked").asInt()).isEqualTo(30);
        assertThat(note.path("totalPaise").asLong()).isEqualTo(order.path("amountPaise").asLong() * 2 / 30);
        assertThat(note.path("amount").decimalValue())
                .isEqualByComparingTo(java.math.BigDecimal.valueOf(order.path("amountPaise").asLong() * 2 / 30, 2));
        assertThat(jdbc.queryForObject("SELECT held_from FROM credit_notes WHERE placement_id = ?::uuid",
                java.time.LocalDate.class, b.placementId())).isEqualTo(istToday().minusDays(2));
    }

    @Test
    void aSameDayRestoreCreditsNothing() {
        Boosted b = boosted("Samedaypur");
        listingBecomes(b, 2, PropertyStatus.PENDING_REVIEW);
        listingBecomes(b, 3, PropertyStatus.ACTIVE);

        assertThat(placementRow(b).get("status")).isEqualTo("ACTIVE");
        assertThat(placementRow(b).get("paused_from")).isNull();
        assertThat(get(b.orderPath(), b.seller()).getBody().path("creditNotes")).isEmpty();
    }

    @Test
    void aTakedownDuringAHoldReleasesWithOneNoteFromTheHoldDay() {
        Boosted b = boosted("Takedownpur");
        listingBecomes(b, 2, PropertyStatus.PENDING_REVIEW);
        backdate(b, 2);

        listingBecomes(b, 3, PropertyStatus.ARCHIVED);

        assertThat(freeFeatured(b.scope())).isEqualTo(b.freeBefore());
        JsonNode order = get(b.orderPath(), b.seller()).getBody();
        JsonNode placement = order.path("placements").get(0);
        assertThat(placement.path("status").asString()).isEqualTo("RELEASED");
        assertThat(placement.path("releasedOn").asString()).isEqualTo(istToday().toString());
        assertThat(placement.path("pausedFrom").isNull()).isTrue();
        assertThat(order.path("creditNotes")).hasSize(1);
        JsonNode note = order.path("creditNotes").get(0);
        assertThat(note.path("reason").asString()).isEqualTo("LISTING_CLOSED");
        // Counted from the hold day: the two held days and the rest of the booking.
        assertThat(note.path("daysUnused").asInt()).isEqualTo(30);
        assertThat(note.path("totalPaise").asLong()).isEqualTo(order.path("amountPaise").asLong());
    }

    @Test
    void eachHoldGetsItsOwnCreditNote() {
        Boosted b = boosted("Twicepur");
        // First hold: three days, then restored.
        listingBecomes(b, 2, PropertyStatus.PENDING_REVIEW);
        backdate(b, 3);
        listingBecomes(b, 3, PropertyStatus.ACTIVE);
        // Second hold: as if it began yesterday, then restored.
        listingBecomes(b, 4, PropertyStatus.PENDING_REVIEW);
        jdbc.update("UPDATE placements SET paused_from = ? WHERE id = ?::uuid", istToday().minusDays(1),
                b.placementId());
        listingBecomes(b, 5, PropertyStatus.ACTIVE);

        List<Map<String, Object>> notes = jdbc.queryForList(
                "SELECT reason, held_from, days_unused FROM credit_notes WHERE placement_id = ?::uuid ORDER BY held_from",
                b.placementId());
        assertThat(notes).hasSize(2);
        assertThat(notes).allSatisfy(note -> assertThat(note.get("reason")).isEqualTo("REVIEW_HOLD"));
        assertThat(notes.get(0).get("held_from").toString()).isEqualTo(istToday().minusDays(3).toString());
        assertThat(notes.get(0).get("days_unused")).isEqualTo(3);
        assertThat(notes.get(1).get("held_from").toString()).isEqualTo(istToday().minusDays(1).toString());
        assertThat(notes.get(1).get("days_unused")).isEqualTo(1);
        assertThat(placementRow(b).get("status")).isEqualTo("ACTIVE");
        assertThat(placementRow(b).get("paused_from")).isNull();
    }

    @Test
    void aBookingThatEndsDuringAHoldIsCreditedItsHeldDaysWhenTheHoldIsResolved() {
        // Resolved by a restore ...
        Boosted restored = boosted("Lapsepur");
        listingBecomes(restored, 2, PropertyStatus.PENDING_REVIEW);
        endedDuringTheHold(restored);
        listingBecomes(restored, 3, PropertyStatus.ACTIVE);
        assertHeldDaysCredited(restored);

        // ... or by a close.
        Boosted closed = boosted("Lapseclosepur");
        listingBecomes(closed, 2, PropertyStatus.PENDING_REVIEW);
        endedDuringTheHold(closed);
        listingBecomes(closed, 3, PropertyStatus.SOLD);
        assertHeldDaysCredited(closed);
    }

    /** Booked [today-5, today-1), held from today-3, and swept as finished. */
    private void endedDuringTheHold(Boosted b) {
        jdbc.update("UPDATE placements SET starts_on = ?, ends_on = ?, paused_from = ? WHERE id = ?::uuid",
                istToday().minusDays(5), istToday().minusDays(1), istToday().minusDays(3), b.placementId());
        placementService.expireFinished();
        assertThat(placementRow(b).get("status")).isEqualTo("EXPIRED");
    }

    private void assertHeldDaysCredited(Boosted b) {
        Map<String, Object> row = placementRow(b);
        assertThat(row.get("status")).isEqualTo("EXPIRED");
        assertThat(row.get("paused_from")).isNull();
        assertThat(row.get("ends_on").toString()).isEqualTo(istToday().minusDays(1).toString());
        JsonNode order = get(b.orderPath(), b.seller()).getBody();
        assertThat(order.path("creditNotes")).hasSize(1);
        JsonNode note = order.path("creditNotes").get(0);
        assertThat(note.path("reason").asString()).isEqualTo("REVIEW_HOLD");
        assertThat(note.path("daysUnused").asInt()).isEqualTo(2);
        assertThat(note.path("daysBooked").asInt()).isEqualTo(4);
    }

    private int freeFeatured(String scope) {
        var response = http.get().uri(b -> b.path("/api/v1/packages").queryParam("scope", scope).build())
                .retrieve().toEntity(JsonNode.class);
        for (JsonNode pkg : response.getBody()) {
            if ("BOOST_CITY_HOME".equals(pkg.path("code").asString())) {
                return pkg.path("freeSlots").path("CITY_HOME_FEATURED").asInt();
            }
        }
        throw new AssertionError("BOOST_CITY_HOME is not on sale: " + response.getBody());
    }

    /**
     * Two sellers both see six free featured slots and both go to pay. The
     * boost pays first and takes one; the audience maximizer needs all six and
     * now cannot have them. Its buyer has paid, so the money must go back —
     * before this, the webhook transaction rolled back on the constraint, the
     * provider's retry was ignored as a replay, and the sweep later marked the
     * paid order "abandoned".
     */
    @Test
    void aBuyerWhoseSlotsSoldWhilePayingIsRefundedAndGetsNothing() {
        String city = "Racepur-" + UUID.randomUUID().toString().substring(0, 8);
        UUID late = UUID.randomUUID();
        UUID lateListing = UUID.randomUUID();
        UUID early = UUID.randomUUID();
        UUID earlyListing = UUID.randomUUID();
        publishListing(lateListing, late, 1, PropertyStatus.ACTIVE, city);
        publishListing(earlyListing, early, 1, PropertyStatus.ACTIVE, city);
        await().atMost(Duration.ofSeconds(30))
                .until(() -> listingStatus(lateListing) != null && listingStatus(earlyListing) != null);

        JsonNode maximizer = checkout(late,
                Map.of("packageCode", "AUDIENCE_MAXIMIZER", "propertyId", lateListing.toString()));
        JsonNode boost = checkout(early,
                Map.of("packageCode", "BOOST_CITY_HOME", "propertyId", earlyListing.toString()));
        UUID orderId = UUID.fromString(maximizer.path("orderId").asString());

        assertThat(pay(boost.path("gatewayOrderId").asString(), "evt_" + UUID.randomUUID())
                .path("fulfilled").asBoolean()).isTrue();
        String event = "evt_" + UUID.randomUUID();
        assertThat(pay(maximizer.path("gatewayOrderId").asString(), event)
                .path("fulfilled").asBoolean()).isFalse();

        // Refunded, with the provider's refund id, and told so.
        JsonNode order = get("/api/v1/orders/" + orderId, late).getBody();
        assertThat(order.path("status").asString()).isEqualTo("REFUNDED");
        assertThat(order.path("refundedAt").isNull()).isFalse();
        assertThat(jdbc.queryForObject("SELECT gateway_refund_id FROM orders WHERE id = ?", String.class, orderId))
                .startsWith("rfnd_");
        JsonNode notice = singleNotice(late, "IN_APP");
        assertThat(singleNotice(late, "EMAIL").path("template").asString()).isEqualTo("billing.refund_issued");
        // The catalogue's id (§3.17.4), sent once the refund is confirmed.
        assertThat(notice.path("template").asString()).isEqualTo("billing.refund_issued");
        assertThat(notice.path("params").path("reasonCode").asString()).isEqualTo("slot_unavailable");
        assertThat(notice.path("params").path("amount").asString()).isNotBlank();
        // A refund cites the refunded payment's invoice when there is one; this payment was refunded before
        // fulfilment, so it was never invoiced, and the notice names no invoice (the template says "your order").
        assertThat(jdbc.queryForObject("SELECT count(*) FROM invoices WHERE order_id = ?", Long.class, orderId))
                .isZero();
        assertThat(notice.path("params").has("invoiceNumber")).isFalse();

        // Nothing delivered — not even the hero slot, which was free: all or nothing.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM placements WHERE order_id = ?", Long.class, orderId))
                .isZero();
        assertThat(internalLive("CITY_HOME_HERO", city).path("listingIds").toString())
                .doesNotContain(lateListing.toString());
        assertThat(outboxCount(EventTypes.ORDER_PAID, late)).isZero();
        assertThat(get("/api/v1/orders/" + orderId + "/invoice", late).getStatusCode().value()).isEqualTo(404);

        // The early buyer's boost is untouched.
        assertThat(internalLive("CITY_HOME_FEATURED", city).path("listingIds").toString())
                .contains(earlyListing.toString());

        // A redelivered webhook changes nothing, and the retry job finds nothing owed.
        assertThat(pay(maximizer.path("gatewayOrderId").asString(), event).path("fulfilled").asBoolean()).isFalse();
        assertThat(get("/api/v1/orders/" + orderId, late).getBody().path("status").asString()).isEqualTo("REFUNDED");
    }

    @Test
    void onlyTheOwnerMayPromoteAListing() {
        UUID owner = UUID.randomUUID();
        UUID listing = UUID.randomUUID();
        publishListing(listing, owner, 1, PropertyStatus.ACTIVE, "Ownerville");
        await().atMost(Duration.ofSeconds(30)).until(() -> listingStatus(listing) != null);

        // A boost that is on sale under the default delivery gate, so the
        // refusal is about ownership and not about the package (PlacementGateIT).
        // Someone else's listing is 400 listing_not_eligible (§3.14, BE2-20).
        var response = post("/api/v1/checkout", UUID.randomUUID(), Role.OWNER,
                Map.of("packageCode", "BOOST_CITY_HOME", "propertyId", listing.toString()));
        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(response.getBody().path("code").asString()).isEqualTo("listing_not_eligible");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM orders WHERE property_id = ?", Long.class, listing))
                .as("no order made").isZero();
    }

    @Test
    void internalPlacementsNeedAServiceToken() {
        var response = http.get().uri("/internal/placements/live?surface=NATIONAL_HOME_HERO")
                .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.user(UUID.randomUUID(), Role.ADMIN)))
                .retrieve().toBodilessEntity();
        assertThat(response.getStatusCode().value()).isEqualTo(403);
    }

    // -- coupons -------------------------------------------------------------

    /**
     * Twenty buyers race for a five-use coupon. Exactly five checkouts succeed;
     * the rest are refused, the counter stops at five, and the five winners'
     * invoices then take consecutive serials with no gaps or duplicates even
     * though they are paid concurrently too.
     */
    @Test
    void aFiveUseCouponIsRedeemedExactlyFiveTimesUnderConcurrency() throws Exception {
        String code = "RACE" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        var created = post("/api/v1/admin/coupons", UUID.randomUUID(), Role.ADMIN, Map.of(
                "code", code, "percentOff", 20, "maxRedemptions", 5, "perUserLimit", 1,
                "packageCodes", List.of("LISTING_25")));
        assertThat(created.getStatusCode().value()).isEqualTo(201);

        int buyers = 20;
        List<Callable<ResponseEntity<JsonNode>>> attempts = new ArrayList<>();
        for (int i = 0; i < buyers; i++) {
            UUID buyer = UUID.randomUUID();
            attempts.add(() -> post("/api/v1/checkout", buyer, Role.AGENT,
                    Map.of("packageCode", "LISTING_25", "couponCode", code.toLowerCase())));
        }
        List<ResponseEntity<JsonNode>> results = runTogether(attempts);

        List<JsonNode> won = results.stream().filter(r -> r.getStatusCode().value() == 201)
                .map(ResponseEntity::getBody).toList();
        long refused = results.stream().filter(r -> r.getStatusCode().value() == 409).count();

        assertThat(won).hasSize(5);
        assertThat(refused).isEqualTo(15);
        assertThat(won).allSatisfy(body -> {
            assertThat(body.path("discountPaise").asLong()).isEqualTo(69_980);
            assertThat(body.path("amountPaise").asLong()).isEqualTo(349_900 - 69_980);
        });
        assertThat(jdbc.queryForObject("SELECT redeemed_count FROM coupons WHERE code = ?", Integer.class, code))
                .isEqualTo(5);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM coupon_redemptions r JOIN coupons c ON c.id = r.coupon_id WHERE c.code = ?
                """, Long.class, code)).isEqualTo(5);

        // Pay all five at once: invoice numbering must stay gapless.
        List<Callable<ResponseEntity<JsonNode>>> payments = won.stream()
                .<Callable<ResponseEntity<JsonNode>>>map(body -> () -> webhook(
                        body.path("gatewayOrderId").asString(), "evt_" + UUID.randomUUID()))
                .toList();
        assertThat(runTogether(payments)).allSatisfy(r -> assertThat(r.getBody().path("fulfilled").asBoolean())
                .isTrue());

        List<Long> serials = jdbc.queryForList("""
                SELECT sequence_number FROM invoices
                WHERE financial_year = (SELECT max(financial_year) FROM invoices)
                ORDER BY sequence_number
                """, Long.class);
        assertThat(serials).containsExactlyElementsOf(
                LongStream.rangeClosed(1, serials.size()).boxed().toList());
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM invoices i JOIN orders o ON o.id = i.order_id
                WHERE o.coupon_code = ? AND i.discount_paise = 69980
                """, Long.class, code)).isEqualTo(5);

        // PM-SELLER-06: each receipt gives the paid amount and the discount in paise.
        List<JsonNode> receipts = jdbc.queryForList("SELECT payload::text FROM outbox_events WHERE event_type = ?",
                String.class, EventTypes.NOTIFICATION_REQUESTED).stream()
                .map(row -> objectMapper.readTree(row).path("payload"))
                .filter(payload -> "IN_APP".equals(payload.path("channel").asString())
                        && "billing.receipt".equals(payload.path("template").asString())
                        && code.equalsIgnoreCase(payload.path("params").path("couponCode").asString("")))
                .toList();
        assertThat(receipts).hasSize(5).allSatisfy(receipt -> {
            assertThat(receipt.path("params").path("amountPaise").asString()).isEqualTo("279920");
            assertThat(receipt.path("params").path("discountPaise").asString()).isEqualTo("69980");
            assertThat(receipt.path("params").path("invoiceNumber").asString()).matches("NIV/\\d{4}-\\d{2}/\\d{6}");
        });
    }

    /**
     * A declined attempt keeps the coupon use (review B2-W2-3): the same
     * provider order can still be paid at the discounted price. The use moves
     * to the new order when the buyer retries, which closes the old one.
     */
    @Test
    void aFailedPaymentKeepsTheCouponUseUntilTheOrderIsRetried() {
        String code = "BACK" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        post("/api/v1/admin/coupons", UUID.randomUUID(), Role.ADMIN,
                Map.of("code", code, "amountOffPaise", 10_000, "maxRedemptions", 1));

        UUID buyer = UUID.randomUUID();
        JsonNode checkout = checkout(buyer, Map.of("packageCode", "LISTING_5", "couponCode", code));
        assertThat(checkout.path("amountPaise").asLong()).isEqualTo(89_900);

        String failed = """
                {"id":"evt_fail_%s","event":"payment.failed","payload":{"payment":{"entity":\
                {"id":"pay_x","order_id":"%s","error_description":"card declined"}}}}"""
                .formatted(UUID.randomUUID(), checkout.path("gatewayOrderId").asString());
        http.post().uri("/api/v1/payments/webhook").contentType(MediaType.APPLICATION_JSON)
                .header("X-Nivas-Signature", gateway.signForTesting(failed)).body(failed)
                .retrieve().toBodilessEntity();

        String orderPath = "/api/v1/orders/" + checkout.path("orderId").asString();
        assertThat(get(orderPath, buyer).getBody().path("status").asString()).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT redeemed_count FROM coupons WHERE code = ?", Integer.class, code))
                .isEqualTo(1);
        // Still held: nobody else gets it while the order can be paid.
        assertThat(post("/api/v1/checkout", UUID.randomUUID(), Role.OWNER,
                Map.of("packageCode", "LISTING_5", "couponCode", code)).getStatusCode().value()).isEqualTo(409);

        // The retry closes the old order and takes the use over.
        ResponseEntity<JsonNode> retried = post(orderPath + "/retry", buyer, Role.OWNER, Map.of());
        assertThat(retried.getStatusCode().value()).as("%s", retried.getBody()).isEqualTo(201);
        assertThat(retried.getBody().path("couponCode").asString()).isEqualTo(code);
        assertThat(get(orderPath, buyer).getBody().path("status").asString()).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT redeemed_count FROM coupons WHERE code = ?", Integer.class, code))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT order_id FROM coupon_redemptions r JOIN coupons c "
                + "ON c.id = r.coupon_id WHERE c.code = ?", UUID.class, code).toString())
                .isEqualTo(retried.getBody().path("orderId").asString());
    }

    // -- sweep findings ------------------------------------------------------

    /** API-3: a forged or unsigned delivery must not use up the event id. */
    @Test
    void anUnverifiedDeliveryDoesNotBlockTheGenuineOne() {
        UUID seller = UUID.randomUUID();
        JsonNode checkout = checkout(seller, Map.of("packageCode", "LISTING_5"));
        String event = "evt_" + UUID.randomUUID();
        String body = capturedBody(event, checkout.path("gatewayOrderId").asString());

        var forged = rawWebhook(body, "0".repeat(64));
        assertThat(forged.getStatusCode().value()).isEqualTo(401);
        assertThat(forged.getBody().path("fulfilled").asBoolean()).isFalse();
        var unsigned = rawWebhook(body, null);
        assertThat(unsigned.getStatusCode().value()).isEqualTo(401);
        assertThat(unsigned.getBody().path("fulfilled").asBoolean()).isFalse();

        var genuine = rawWebhook(body, gateway.signForTesting(body));
        assertThat(genuine.getBody().path("fulfilled").asBoolean()).as("genuine: %s", genuine.getBody()).isTrue();
        assertThat(get("/api/v1/me/entitlements", seller).getBody().path("packageCode").asString())
                .isEqualTo("LISTING_5");
        // Every delivery is still on record for inspection, and the replay guard
        // still holds. The two unverified ones are kept as hashes only (BE2-08),
        // under the body's hash rather than the event id the body claims.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_events WHERE event_id = ?", Long.class, event))
                .isEqualTo(1);
        List<String> rejected = jdbc.queryForList(
                "SELECT payload->>'bodySha256' FROM payment_events WHERE event_id = ? AND NOT signature_valid",
                String.class, "rejected:" + sha256(body));
        assertThat(rejected).containsExactly(sha256(body), sha256(body));
        assertThat(rawWebhook(body, gateway.signForTesting(body)).getBody().path("fulfilled").asBoolean()).isFalse();
        assertThat(outboxCount(EventTypes.ORDER_PAID, seller)).isEqualTo(1);
    }

    /** API-4: a capture that follows a declined attempt on the same order is fulfilled. */
    @Test
    void aCaptureAfterAFailedAttemptIsFulfilled() {
        UUID seller = UUID.randomUUID();
        JsonNode checkout = checkout(seller, Map.of("packageCode", "LISTING_5"));
        String gatewayOrderId = checkout.path("gatewayOrderId").asString();
        String failed = """
                {"id":"evt_fail_%s","event":"payment.failed","payload":{"payment":{"entity":\
                {"id":"pay_x","order_id":"%s","error_description":"card declined"}}}}"""
                .formatted(UUID.randomUUID(), gatewayOrderId);
        assertThat(rawWebhook(failed, gateway.signForTesting(failed)).getStatusCode().value()).isEqualTo(200);
        assertThat(get("/api/v1/orders/" + checkout.path("orderId").asString(), seller).getBody()
                .path("status").asString()).isEqualTo("FAILED");

        JsonNode paid = pay(gatewayOrderId, "evt_" + UUID.randomUUID());
        assertThat(paid.path("fulfilled").asBoolean()).isTrue();
        assertThat(get("/api/v1/orders/" + checkout.path("orderId").asString(), seller).getBody()
                .path("status").asString()).isEqualTo("PAID");
        assertThat(get("/api/v1/me/entitlements", seller).getBody().path("packageCode").asString())
                .isEqualTo("LISTING_5");
    }

    /** API-7: a dashboard loading several widgets at once on first sign-in. */
    @Test
    void firstEntitlementReadsDoNotRace() throws Exception {
        // A few rounds: one round of a race can pass by luck.
        for (int round = 0; round < 5; round++) {
            UUID seller = UUID.randomUUID();
            List<Callable<ResponseEntity<JsonNode>>> reads = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                reads.add(() -> get("/api/v1/me/entitlements", seller));
            }
            assertThat(runTogether(reads)).allSatisfy(r -> assertThat(r.getStatusCode().value())
                    .as("%s", r.getBody()).isEqualTo(200));
            assertThat(jdbc.queryForObject("SELECT count(*) FROM subscriptions WHERE user_id = ?", Long.class,
                    seller)).isEqualTo(1);
        }
    }

    /**
     * API-8: a city slot promotes a listing on its own city's page, nowhere else.
     * Since BE2-14 the scope is taken from the listing replica and whatever the
     * client sends is ignored, so the order is for the listing's own city slug
     * however the client spells another city or its own.
     *
     * <p>DEC-61 (ruling on DEC-42): a client city is ignored, never refused, and
     * the responses show the booked scope. DEC-62: {@code listingId} is
     * canonical, {@code propertyId} a deprecated alias, and the two naming
     * different listings is 400 {@code invalid_parameter}.
     */
    @Test
    void aCityPlacementMustBeForTheListingsOwnCity() {
        UUID seller = UUID.randomUUID();
        UUID listing = UUID.randomUUID();
        String token = UUID.randomUUID().toString().substring(0, 8);
        String city = "Scope Pur " + token;
        String citySlug = "scope-pur-" + token;
        publishListing(listing, seller, 1, PropertyStatus.ACTIVE, city);
        await().atMost(Duration.ofSeconds(30)).until(() -> listingStatus(listing) != null);

        var elsewhere = post("/api/v1/checkout", seller, Role.OWNER, Map.of("packageCode", "BOOST_CITY_HOME",
                "propertyId", listing.toString(), "city", "Nowhere-" + UUID.randomUUID()));
        assertThat(elsewhere.getStatusCode().value()).as("%s", elsewhere.getBody()).isEqualTo(201);
        assertThat(orderScope(elsewhere.getBody())).isEqualTo(citySlug);
        assertThat(elsewhere.getBody().path("scopeKey").asString()).isEqualTo(citySlug);
        assertThat(elsewhere.getBody().path("scopeName").asString()).isEqualTo(city);
        assertThat(elsewhere.getBody().path("listingId").asString()).isEqualTo(listing.toString());
        JsonNode order = get("/api/v1/orders/" + elsewhere.getBody().path("orderId").asString(), seller).getBody();
        assertThat(order.path("scopeKey").asString()).isEqualTo(citySlug);
        assertThat(order.path("scopeName").asString()).isEqualTo(city);
        assertThat(order.path("listingId").asString()).isEqualTo(listing.toString());

        // listingId is the contract's name; the old name still works, and both
        // naming different listings is refused rather than guessed at.
        var canonical = post("/api/v1/checkout", seller, Role.OWNER, Map.of("packageCode", "BOOST_CITY_HOME",
                "listingId", listing.toString()));
        assertThat(canonical.getStatusCode().value()).as("%s", canonical.getBody()).isEqualTo(201);
        assertThat(orderScope(canonical.getBody())).isEqualTo(citySlug);
        var same = post("/api/v1/checkout", seller, Role.OWNER, Map.of("packageCode", "BOOST_CITY_HOME",
                "listingId", listing.toString(), "propertyId", listing.toString()));
        assertThat(same.getStatusCode().value()).isEqualTo(201);
        var differ = post("/api/v1/checkout", seller, Role.OWNER, Map.of("packageCode", "BOOST_CITY_HOME",
                "listingId", listing.toString(), "propertyId", UUID.randomUUID().toString()));
        assertThat(differ.getStatusCode().value()).isEqualTo(400);
        assertThat(differ.getBody().path("code").asString()).isEqualTo("invalid_parameter");

        var own = post("/api/v1/checkout", seller, Role.OWNER, Map.of("packageCode", "BOOST_CITY_HOME",
                "propertyId", listing.toString(), "city", " " + city.toUpperCase() + " "));
        assertThat(own.getStatusCode().value()).as("%s", own.getBody()).isEqualTo(201);
        assertThat(orderScope(own.getBody())).isEqualTo(citySlug);

        // Paid, the slot is booked in the listing's own city and nowhere else.
        pay(elsewhere.getBody().path("gatewayOrderId").asString(), "evt_" + UUID.randomUUID());
        assertThat(jdbc.queryForList("SELECT DISTINCT scope_key FROM placements WHERE property_id = ?",
                String.class, listing)).containsExactly(citySlug);
    }

    private String orderScope(JsonNode checkout) {
        return jdbc.queryForObject("SELECT city FROM orders WHERE id = ?", String.class,
                UUID.fromString(checkout.path("orderId").asString()));
    }

    /** API-9 / PM-8: a smaller pack that would strand live listings is refused before payment. */
    @Test
    void aDowngradeThatWouldStrandLiveListingsIsRefused() {
        UUID seller = UUID.randomUUID();
        JsonNode big = checkout(seller, Map.of("packageCode", "LISTING_25"));
        assertThat(pay(big.path("gatewayOrderId").asString(), "evt_" + UUID.randomUUID())
                .path("fulfilled").asBoolean()).isTrue();
        List<UUID> live = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            UUID listing = UUID.randomUUID();
            publishListing(listing, seller, 1, PropertyStatus.ACTIVE, "Packpur");
            live.add(listing);
        }
        await().atMost(Duration.ofSeconds(30)).until(() -> live.stream().allMatch(id -> listingStatus(id) != null));

        var refused = post("/api/v1/checkout", seller, Role.OWNER, Map.of("packageCode", "LISTING_5"));
        assertThat(refused.getStatusCode().value()).isEqualTo(409);
        assertThat(refused.getBody().path("detail").asString())
                .isEqualTo("You have 6 live listings; this pack allows 5. Archive some first or choose a bigger pack.");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM orders WHERE user_id = ?", Long.class, seller))
                .isEqualTo(1);
        assertThat(get("/api/v1/me/entitlements", seller).getBody().path("packageCode").asString())
                .isEqualTo("LISTING_25");

        // Renewing the same pack, or anything that still fits, is unaffected.
        assertThat(post("/api/v1/checkout", seller, Role.OWNER, Map.of("packageCode", "LISTING_25"))
                .getStatusCode().value()).isEqualTo(201);
        publishListing(live.getFirst(), seller, 2, PropertyStatus.ARCHIVED, "Packpur");
        await().atMost(Duration.ofSeconds(30)).until(() -> "ARCHIVED".equals(listingStatus(live.getFirst())));
        assertThat(post("/api/v1/checkout", seller, Role.OWNER, Map.of("packageCode", "LISTING_5"))
                .getStatusCode().value()).isEqualTo(201);
    }

    /** W3-QA1-BE1-3: what listing-service asks before it refuses a publish. */
    @Test
    void internalEntitlementsSayWhatTheSellerMayDoNow() {
        UUID seller = UUID.randomUUID();
        assertThat(http.get().uri("/internal/entitlements/{id}", seller).retrieve().toBodilessEntity()
                .getStatusCode().value()).isEqualTo(401);
        assertThat(get("/internal/entitlements/" + seller, seller).getStatusCode().value())
                .as("a seller's own token is not a service token").isEqualTo(403);

        JsonNode free = internalEntitlement(seller);
        assertThat(free.path("packageCode").asString()).isEqualTo("FREE_LISTING");
        assertThat(free.path("listingLimit").asInt()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM subscriptions WHERE user_id = ?", Long.class, seller))
                .as("asking creates nothing").isZero();

        JsonNode checkout = checkout(seller, Map.of("packageCode", "LISTING_5"));
        pay(checkout.path("gatewayOrderId").asString(), "evt_" + UUID.randomUUID());
        JsonNode paid = internalEntitlement(seller);
        assertThat(paid.path("userId").asString()).isEqualTo(seller.toString());
        assertThat(paid.path("packageCode").asString()).isEqualTo("LISTING_5");
        assertThat(paid.path("listingLimit").asInt()).isEqualTo(5);
        // The same answer as the event; the database keeps microseconds, the event nanoseconds.
        JsonNode event = singleOutboxPayload(EventTypes.ENTITLEMENT_CHANGED, seller);
        assertThat(paid.propertyNames()).containsExactlyInAnyOrderElementsOf(event.propertyNames());
        assertThat(Duration.between(Instant.parse(event.path("validUntil").asString()),
                Instant.parse(paid.path("validUntil").asString())).abs()).isLessThan(Duration.ofMillis(1));

        // Lapsed, before the expiry job has run.
        jdbc.update("UPDATE subscriptions SET started_at = now() - interval '91 days', "
                + "expires_at = now() - interval '1 day' WHERE user_id = ?", seller);
        assertThat(internalEntitlement(seller).path("packageCode").asString()).isEqualTo("FREE_LISTING");
    }

    // -- expiry --------------------------------------------------------------

    @Test
    void theExpiryJobRetiresALapsedPlanAndAnnouncesTheFreeTier() {
        UUID seller = UUID.randomUUID();
        Instant started = Instant.now().minus(Duration.ofDays(100));
        jdbc.update("""
                INSERT INTO subscriptions (user_id, package_id, status, started_at, expires_at)
                SELECT ?, id, 'ACTIVE', ?, ? FROM packages WHERE code = 'LISTING_5'
                """, seller, Timestamp.from(started), Timestamp.from(started.plus(Duration.ofDays(90))));

        assertThat(expiryJob.expireSubscriptions()).isGreaterThanOrEqualTo(1);

        assertThat(jdbc.queryForObject("SELECT status FROM subscriptions WHERE user_id = ?", String.class, seller))
                .isEqualTo("EXPIRED");
        JsonNode change = singleOutboxPayload(EventTypes.ENTITLEMENT_CHANGED, seller);
        assertThat(change.path("packageCode").asString()).isEqualTo("FREE_LISTING");
        assertThat(change.path("listingLimit").asInt()).isEqualTo(1);
        assertThat(change.path("validUntil").isNull()).isTrue();
    }

    // -- helpers -------------------------------------------------------------

    private JsonNode checkout(UUID user, Map<String, ?> body) {
        var response = post("/api/v1/checkout", user, Role.OWNER, body);
        assertThat(response.getStatusCode().value()).as("checkout: %s", response.getBody()).isEqualTo(201);
        return response.getBody();
    }

    private JsonNode pay(String gatewayOrderId, String eventId) {
        var response = webhook(gatewayOrderId, eventId);
        assertThat(response.getStatusCode().value()).as("webhook: %s", response.getBody()).isEqualTo(200);
        return response.getBody();
    }

    private ResponseEntity<JsonNode> webhook(String gatewayOrderId, String eventId) {
        String body = capturedBody(eventId, gatewayOrderId);
        return rawWebhook(body, gateway.signForTesting(body));
    }

    private static String capturedBody(String eventId, String gatewayOrderId) {
        return """
                {"id":"%s","event":"payment.captured","payload":{"payment":{"entity":\
                {"id":"pay_%s","order_id":"%s"}}}}"""
                .formatted(eventId, UUID.randomUUID().toString().substring(0, 12), gatewayOrderId);
    }

    private ResponseEntity<JsonNode> rawWebhook(String body, String signature) {
        var request = http.post().uri("/api/v1/payments/webhook").contentType(MediaType.APPLICATION_JSON);
        if (signature != null) {
            request = request.header("X-Nivas-Signature", signature);
        }
        return request.body(body).retrieve().toEntity(JsonNode.class);
    }

    private ResponseEntity<JsonNode> post(String path, UUID user, Role role, Object body) {
        return http.post().uri(path)
                .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.user(user, role)))
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve().toEntity(JsonNode.class);
    }

    private ResponseEntity<JsonNode> get(String path, UUID user) {
        return http.get().uri(path)
                .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.user(user, Role.OWNER)))
                .retrieve().toEntity(JsonNode.class);
    }

    private JsonNode internalLive(String surface, String scope) {
        var response = http.get().uri(b -> b.path("/internal/placements/live")
                        .queryParam("surface", surface).queryParam("scope", scope).build())
                .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.service("search-service")))
                .retrieve().toEntity(JsonNode.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        return response.getBody();
    }

    private JsonNode internalEntitlement(UUID seller) {
        var response = http.get().uri("/internal/entitlements/{id}", seller)
                .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.service("listing-service")))
                .retrieve().toEntity(JsonNode.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        return response.getBody();
    }

    /** The envelope's payload of the one outbox row of a type for a user. */
    private JsonNode singleOutboxPayload(String type, UUID user) {
        List<String> rows = jdbc.queryForList(
                "SELECT payload::text FROM outbox_events WHERE event_type = ? AND aggregate_id = ?",
                String.class, type, user.toString());
        assertThat(rows).as("%s rows for %s", type, user).hasSize(1);
        return objectMapper.readTree(rows.getFirst()).path("payload");
    }

    private long outboxCount(String type, UUID user) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE event_type = ? AND aggregate_id = ?",
                Long.class, type, user.toString());
    }

    private String outboxTopic(String type, UUID user) {
        return jdbc.queryForObject(
                "SELECT DISTINCT topic FROM outbox_events WHERE event_type = ? AND aggregate_id = ?",
                String.class, type, user.toString());
    }

    /** The one notification command for this user on this channel. */
    private JsonNode singleNotice(UUID user, String channel) {
        List<JsonNode> rows = jdbc.queryForList(
                "SELECT payload::text FROM outbox_events WHERE event_type = ? AND aggregate_id = ?",
                String.class, EventTypes.NOTIFICATION_REQUESTED, user.toString()).stream()
                .map(row -> objectMapper.readTree(row).path("payload"))
                .filter(payload -> channel.equals(payload.path("channel").asString()))
                .toList();
        assertThat(rows).as("%s notices for %s", channel, user).hasSize(1);
        return rows.getFirst();
    }

    private String listingStatus(UUID listing) {
        return jdbc.query("SELECT status FROM listing_ref WHERE id = ?",
                rs -> rs.next() ? rs.getString(1) : null, listing);
    }

    private void publishListing(UUID id, UUID owner, long version, PropertyStatus status, String city) {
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
    }

    private static String sha256(String text) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static <T> List<T> runTogether(List<Callable<T>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> task : tasks) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return task.call();
                }));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get());
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
