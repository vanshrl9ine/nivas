package com.nivas.billing.details;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.RestClient;

import com.nivas.billing.gateway.MockPaymentGateway;
import com.nivas.contracts.identity.Role;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;

import tools.jackson.databind.JsonNode;

/**
 * BE2-21 beyond the launch contract ({@code BillingLaunchIT}): buyers without
 * a GSTIN, the order view's invoice block before and after payment, the
 * checkout state, and the database refusing to change an issued invoice. Same
 * context as {@code BillingFlowIT}; the seller is in state 29.
 */
@RequiresDocker
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({ Containers.Postgres.class, Containers.Kafka.class })
class InvoiceGstIT {

    static final String DETAILS = "/api/v1/me/billing-details";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MockPaymentGateway gateway;

    RestClient http;
    UUID buyer;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(status -> true, (req, res) -> { })
                .build();
        buyer = UUID.randomUUID();
    }

    @Test
    void anUnregisteredBuyerIsInvoicedToTheStateTheyChose() {
        ResponseEntity<JsonNode> saved = put(unregistered("27"));
        assertThat(saved.getStatusCode().value()).as("%s", saved.getBody()).isEqualTo(200);
        assertThat(saved.getBody().path("gstin").isNull()).isTrue();
        assertThat(saved.getBody().path("addressLine2").isNull()).as("null, not left out").isTrue();
        assertThat(saved.getBody().path("stateCode").asString()).isEqualTo("27");

        String orderId = buyAndPay(Map.of("packageCode", "LISTING_5"));
        JsonNode invoice = get("/api/v1/orders/" + orderId + "/invoice").getBody();
        assertThat(invoice.path("supplyType").asString()).isEqualTo("INTER");
        assertThat(invoice.path("placeOfSupplyCode").asString()).isEqualTo("27");
        assertThat(invoice.path("placeOfSupply").asString()).isEqualTo("Maharashtra");
        assertThat(invoice.path("buyerLegalName").asString()).isEqualTo("Arjun Mehta");
        assertThat(invoice.path("buyerGstin").isNull()).isTrue();
        assertThat(invoice.path("buyerAddress").asString()).isEqualTo("4 FC Road, Pune, Maharashtra 411004");
        // Nothing configured locally: the seller's registration is absent, never made up.
        assertThat(invoice.path("sellerGstin").isNull()).isTrue();

        JsonNode block = get("/api/v1/orders/" + orderId).getBody().path("invoice");
        assertThat(block.path("gstin").isNull()).isTrue();
        assertThat(block.path("placeOfSupply").asString()).isEqualTo("27-Maharashtra");
        assertThat(block.path("taxLines").size()).isEqualTo(1);
        JsonNode igst = block.path("taxLines").get(0);
        assertThat(igst.path("name").asString()).isEqualTo("IGST");
        assertThat(igst.path("rate").asInt()).isEqualTo(18);
        assertThat(igst.path("amountPaise").asLong()).isEqualTo(invoice.path("igstPaise").asLong());
        assertThat(igst.path("amount").decimalValue()).isEqualByComparingTo(
                BigDecimal.valueOf(invoice.path("igstPaise").asLong()).movePointLeft(2));
        assertThat(block.path("pdfUrl").asString()).isEqualTo("/api/v1/orders/" + orderId + "/invoice.pdf");
    }

    @Test
    void withoutAGstinAKnownStateIsRequiredAndNothingIsSavedOtherwise() {
        Map<String, Object> noState = unregistered(null);
        assertThat(put(noState).getBody().path("code").asString()).isEqualTo("invalid_parameter");
        assertThat(put(unregistered("99")).getStatusCode().value()).isEqualTo(400);
        Map<String, Object> badPin = unregistered("27");
        badPin.put("pincode", "41100");
        ResponseEntity<JsonNode> pin = put(badPin);
        assertThat(pin.getStatusCode().value()).isEqualTo(400);
        assertThat(pin.getBody().path("code").asString()).isEqualTo("validation_failed");
        Map<String, Object> noName = unregistered("27");
        noName.put("legalName", " ");
        assertThat(put(noName).getStatusCode().value()).isEqualTo(400);

        ResponseEntity<JsonNode> none = get(DETAILS);
        assertThat(none.getStatusCode().value()).isEqualTo(204);
        assertThat(none.getHeaders().getCacheControl()).contains("no-store");

        // With a GSTIN its state wins over the one sent.
        Map<String, Object> registered = unregistered("33");
        registered.put("gstin", "29ABCDE1234F1ZW");
        assertThat(put(registered).getBody().path("stateCode").asString()).isEqualTo("29");
    }

    @Test
    void theOrderViewSaysInvoiceNullBeforePaymentAndTheHistoryLeavesItOut() {
        String unpaid = checkout(Map.of("packageCode", "LISTING_5")).path("orderId").asString();
        JsonNode pending = get("/api/v1/orders/" + unpaid).getBody();
        assertThat(pending.has("invoice")).as("%s", pending).isTrue();
        assertThat(pending.path("invoice").isNull()).isTrue();

        // No billing details and no state at checkout: the seller's own state, CGST + SGST, no buyer GSTIN.
        String paid = buyAndPay(Map.of("packageCode", "LISTING_5"));
        JsonNode block = get("/api/v1/orders/" + paid).getBody().path("invoice");
        assertThat(block.path("gstin").isNull()).isTrue();
        assertThat(block.path("placeOfSupply").asString()).isEqualTo("29-Karnataka");
        assertThat(block.path("taxLines").findValuesAsString("name")).containsExactly("CGST", "SGST");
        assertThat(block.path("taxLines").get(0).path("rate").asInt()).isEqualTo(9);

        JsonNode history = get("/api/v1/orders").getBody().path("content");
        assertThat(history.size()).isEqualTo(2);
        history.forEach(order -> assertThat(order.has("invoice")).as("%s", order).isFalse());
    }

    @Test
    void theCheckoutStateMustBeAStateAndIsUsedWithoutSavedDetails() {
        ResponseEntity<JsonNode> atlantis = post("/api/v1/checkout",
                Map.of("packageCode", "LISTING_5", "buyerState", "Atlantis"));
        assertThat(atlantis.getStatusCode().value()).isEqualTo(400);
        assertThat(atlantis.getBody().path("code").asString()).isEqualTo("invalid_parameter");

        String orderId = buyAndPay(Map.of("packageCode", "LISTING_5", "buyerState", "tamil  nadu"));
        JsonNode invoice = get("/api/v1/orders/" + orderId + "/invoice").getBody();
        assertThat(invoice.path("placeOfSupplyCode").asString()).isEqualTo("33");
        assertThat(invoice.path("placeOfSupply").asString()).isEqualTo("Tamil Nadu");
        assertThat(invoice.path("supplyType").asString()).isEqualTo("INTER");
    }

    @Test
    void theDatabaseRefusesToChangeAnIssuedInvoice() {
        String orderId = buyAndPay(Map.of("packageCode", "LISTING_5"));
        Throwable refused = catchThrowable(() -> jdbc.update(
                "UPDATE invoices SET buyer_legal_name = 'Someone else' WHERE order_id = ?::uuid", orderId));
        assertThat(refused).isNotNull();
        assertThat(String.valueOf(refused.getMessage())).contains("cannot be changed");
        assertThat(jdbc.queryForObject("SELECT buyer_legal_name FROM invoices WHERE order_id = ?::uuid",
                String.class, orderId)).isNull();
    }

    @Test
    void anonymousCallersGetNothing() {
        String orderId = buyAndPay(Map.of("packageCode", "LISTING_5"));
        assertThat(http.get().uri("/api/v1/orders/" + orderId + "/invoice.pdf").retrieve().toBodilessEntity()
                .getStatusCode().value()).isEqualTo(401);
        assertThat(http.put().uri(DETAILS).contentType(MediaType.APPLICATION_JSON).body(unregistered("27"))
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(401);
    }

    // ------------------------------------------------------------------------------------------ helpers

    static Map<String, Object> unregistered(String stateCode) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("legalName", "Arjun Mehta");
        d.put("gstin", null);
        d.put("addressLine1", "4 FC Road");
        d.put("addressLine2", null);
        d.put("city", "Pune");
        d.put("stateCode", stateCode);
        d.put("pincode", "411004");
        return d;
    }

    private String buyAndPay(Map<String, Object> body) {
        JsonNode checkout = checkout(body);
        String gatewayOrderId = checkout.path("gateway").path("gatewayOrderId").asString();
        String payload = """
                {"id":"evt_%s","event":"payment.captured","payload":{"payment":{"entity":\
                {"id":"pay_%s","order_id":"%s"}}}}"""
                .formatted(UUID.randomUUID(), UUID.randomUUID().toString().substring(0, 12), gatewayOrderId);
        ResponseEntity<JsonNode> paid = http.post().uri("/api/v1/payments/webhook")
                .contentType(MediaType.APPLICATION_JSON).header("X-Nivas-Signature", gateway.signForTesting(payload))
                .body(payload).retrieve().toEntity(JsonNode.class);
        assertThat(paid.getBody().path("fulfilled").asBoolean()).as("%s", paid.getBody()).isTrue();
        return checkout.path("orderId").asString();
    }

    private JsonNode checkout(Map<String, Object> body) {
        ResponseEntity<JsonNode> r = post("/api/v1/checkout", new HashMap<>(body));
        assertThat(r.getStatusCode().value()).as("checkout: %s", r.getBody()).isEqualTo(201);
        return r.getBody();
    }

    private ResponseEntity<JsonNode> post(String path, Object body) {
        return http.post().uri(path)
                .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.user(buyer, Role.OWNER)))
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toEntity(JsonNode.class);
    }

    private ResponseEntity<JsonNode> get(String path) {
        return http.get().uri(path)
                .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.user(buyer, Role.OWNER)))
                .retrieve().toEntity(JsonNode.class);
    }

    private ResponseEntity<JsonNode> put(Object body) {
        return http.put().uri(DETAILS)
                .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.user(buyer, Role.OWNER)))
                .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toEntity(JsonNode.class);
    }
}
