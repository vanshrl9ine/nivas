package com.nivas.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.RestClient;

import com.nivas.billing.gateway.MockPaymentGateway;
import com.nivas.contracts.identity.Role;
import com.nivas.messaging.EventCodec;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;

import tools.jackson.databind.JsonNode;

/**
 * Launch contract for GST billing details, invoices and credit notes (backlog §3.14 "Billing details", T-26; QA1-G,
 * written red first). UAT-230 API.
 *
 * <p>Pairs with BE2-21 (billing details with the GSTIN checksum, CGST+SGST against IGST from the buyer's GSTIN
 * state, immutable invoices, the PDF) and BE2-04 (credit notes on the order view). The GSTINs are the T-26 examples:
 * {@code 29ABCDE1234F1ZW} (Karnataka) and {@code 27ABCDE1234F1Z0} (Maharashtra) are valid,
 * {@code 29ABCDE1234F1Z5} fails the checksum. The seller of record is in Karnataka (state 29), the default for
 * {@code NIVAS_GST_STATE_CODE}. Same context as {@code BillingFlowIT}; nothing here sends {@code buyerState}: the
 * place of supply comes from the saved GSTIN.
 */
@RequiresDocker
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({ Containers.Postgres.class, Containers.Kafka.class })
@ExtendWith(CheckoutGatewayContractIT.Pending.class)
class BillingLaunchIT {

    static final String KARNATAKA = "29ABCDE1234F1ZW";
    static final String MAHARASHTRA = "27ABCDE1234F1Z0";
    static final String BAD_CHECKSUM = "29ABCDE1234F1Z5";
    static final String DETAILS = "/api/v1/me/billing-details";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MockPaymentGateway gateway;

    @Autowired
    KafkaTemplate<String, String> kafka;

    @Autowired
    EventCodec codec;

    RestClient http;
    UUID buyer;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(status -> true, (req, res) -> { })
                .build();
        buyer = UUID.randomUUID();
    }

    /** §3.14: nothing saved is 204; anonymous is 401. */
    @Test
    void billingDetailsAreEmptyUntilSaved() {
        assertThat(get(DETAILS, buyer, Role.OWNER).getStatusCode().value()).isEqualTo(204);
        assertThat(http.get().uri(DETAILS).retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(401);
    }

    /** T-26: both valid examples are saved, and the state code comes from the GSTIN. */
    @Test
    void validGstinsAreSavedWithTheirState() {
        ResponseEntity<JsonNode> ka = put(DETAILS, buyer, details(KARNATAKA, "29"));
        assertThat(ka.getStatusCode().value()).as("%s", ka.getBody()).isEqualTo(200);
        assertThat(ka.getBody().path("gstin").asString()).isEqualTo(KARNATAKA);
        assertThat(ka.getBody().path("stateCode").asString()).isEqualTo("29");
        JsonNode read = get(DETAILS, buyer, Role.OWNER).getBody();
        assertThat(read.path("gstin").asString()).isEqualTo(KARNATAKA);
        assertThat(read.path("legalName").asString()).isEqualTo("Kavya Rao Properties");

        ResponseEntity<JsonNode> mh = put(DETAILS, buyer, details(MAHARASHTRA, "27"));
        assertThat(mh.getStatusCode().value()).as("%s", mh.getBody()).isEqualTo(200);
        assertThat(mh.getBody().path("stateCode").asString()).isEqualTo("27");
    }

    /** T-26: a checksum or format failure is 400 invalid_gstin and changes nothing. */
    @Test
    void anInvalidGstinIsRefused() {
        assertThat(put(DETAILS, buyer, details(KARNATAKA, "29")).getStatusCode().value()).isEqualTo(200);
        for (String bad : new String[] { BAD_CHECKSUM, "29ABCDE1234F1Z", "29abcde1234f1zw", "99ABCDE1234F1ZW" }) {
            ResponseEntity<JsonNode> r = put(DETAILS, buyer, details(bad, "29"));
            assertThat(r.getStatusCode().value()).as("%s: %s", bad, r.getBody()).isEqualTo(400);
            assertThat(r.getBody().toString()).as(bad).contains("invalid_gstin");
        }
        assertThat(get(DETAILS, buyer, Role.OWNER).getBody().path("gstin").asString()).isEqualTo(KARNATAKA);
    }

    /** UAT-230: a buyer in the seller's state is charged CGST + SGST; the invoice carries their GSTIN. */
    @Test
    void aSameStateBuyerIsChargedCgstAndSgst() {
        put(DETAILS, buyer, details(KARNATAKA, "29"));
        String orderId = buyAndPay("LISTING_5");

        JsonNode invoice = invoice(orderId);
        assertThat(invoice.path("cgstPaise").asLong()).isPositive();
        assertThat(invoice.path("sgstPaise").asLong()).isPositive();
        assertThat(Math.abs(invoice.path("cgstPaise").asLong() - invoice.path("sgstPaise").asLong()))
                .isLessThanOrEqualTo(1);
        assertThat(invoice.path("igstPaise").asLong()).isZero();
        assertAddsUp(invoice);

        JsonNode onOrder = order(orderId).path("invoice");
        assertThat(onOrder.path("number").asString()).isEqualTo(invoice.path("invoiceNumber").asString());
        assertThat(onOrder.path("gstin").asString()).isEqualTo(KARNATAKA);
        assertThat(onOrder.path("placeOfSupply").asString()).containsAnyOf("29", "Karnataka");
        assertThat(onOrder.path("taxLines").size()).as("CGST and SGST lines: %s", onOrder).isEqualTo(2);
    }

    /** UAT-230: a buyer in another state is charged IGST only. */
    @Test
    void anOtherStateBuyerIsChargedIgst() {
        put(DETAILS, buyer, details(MAHARASHTRA, "27"));
        String orderId = buyAndPay("LISTING_5");

        JsonNode invoice = invoice(orderId);
        assertThat(invoice.path("igstPaise").asLong()).isPositive();
        assertThat(invoice.path("cgstPaise").asLong()).isZero();
        assertThat(invoice.path("sgstPaise").asLong()).isZero();
        assertAddsUp(invoice);

        JsonNode onOrder = order(orderId).path("invoice");
        assertThat(onOrder.path("gstin").asString()).isEqualTo(MAHARASHTRA);
        assertThat(onOrder.path("placeOfSupply").asString()).containsAnyOf("27", "Maharashtra");
        assertThat(onOrder.path("taxLines").size()).as("one IGST line: %s", onOrder).isEqualTo(1);
    }

    /** BE2-21: editing billing details after issue does not change an issued invoice; the next order uses them. */
    @Test
    void anIssuedInvoiceNeverChanges() {
        put(DETAILS, buyer, details(KARNATAKA, "29"));
        String first = buyAndPay("LISTING_5");
        JsonNode issued = invoice(first);
        JsonNode issuedOnOrder = order(first).path("invoice");

        assertThat(put(DETAILS, buyer, details(MAHARASHTRA, "27")).getStatusCode().value()).isEqualTo(200);
        assertThat(invoice(first)).isEqualTo(issued);
        assertThat(order(first).path("invoice")).isEqualTo(issuedOnOrder);

        String second = buyAndPay("LISTING_5");
        assertThat(invoice(second).path("igstPaise").asLong()).isPositive();
        assertThat(order(second).path("invoice").path("gstin").asString()).isEqualTo(MAHARASHTRA);
    }

    /** BE2-21: the PDF is for the buyer and admins only; anyone else gets 404; no PDF before payment. */
    @Test
    void theInvoicePdfIsForTheBuyerAndAdminsOnly() {
        put(DETAILS, buyer, details(KARNATAKA, "29"));
        String orderId = buyAndPay("LISTING_5");
        String pdf = "/api/v1/orders/" + orderId + "/invoice.pdf";

        ResponseEntity<byte[]> mine = bytes(pdf, buyer, Role.OWNER);
        assertThat(mine.getStatusCode().value()).isEqualTo(200);
        assertThat(String.valueOf(mine.getHeaders().getContentType())).startsWith("application/pdf");
        assertThat(mine.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION)).startsWith("attachment");
        assertThat(new String(mine.getBody(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        assertThat(bytes(pdf, UUID.randomUUID(), Role.ADMIN).getStatusCode().value()).isEqualTo(200);
        assertThat(bytes(pdf, UUID.randomUUID(), Role.OWNER).getStatusCode().value()).isEqualTo(404);

        String unpaid = orderId(checkout(buyer, "LISTING_5", null));
        assertThat(bytes("/api/v1/orders/" + unpaid + "/invoice.pdf", buyer, Role.OWNER).getStatusCode().value())
                .isEqualTo(404);
    }

    /**
     * BE2-04, UAT-171: a placement released before it ran is credited on the order view, with the invoice's tax
     * split and a number from its own series.
     */
    @Test
    void aReleasedPlacementIsCreditedWithTheInvoiceTax() {
        String city = "Creditpur-" + UUID.randomUUID().toString().substring(0, 8);
        UUID listing = UUID.randomUUID();
        CatalogueContractIT.publishListing(codec, kafka, listing, buyer, 1, "ACTIVE", city);
        await().atMost(Duration.ofSeconds(30)).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM listing_ref WHERE id = ?", Long.class, listing) == 1);
        JsonNode checkout = checkout(buyer, "BOOST_CITY_HOME", listing);
        String orderId = orderId(checkout);
        pay(CatalogueContractIT.gatewayOrderId(checkout));
        JsonNode inv = invoice(orderId);

        String placement = order(orderId).path("placements").get(0).path("placementId").asString();
        assertThat(http.post().uri("/api/v1/admin/placements/{id}/cancel", placement)
                .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.user(UUID.randomUUID(), Role.ADMIN)))
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("reason", "qa1 launch IT: buyer refund"))
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(204);

        JsonNode notes = order(orderId).path("creditNotes");
        assertThat(notes.size()).as("credit notes: %s", notes).isEqualTo(1);
        JsonNode note = notes.get(0);
        assertThat(note.path("number").asString()).isNotBlank().isNotEqualTo(inv.path("invoiceNumber").asString());
        assertThat(note.path("invoiceNumber").asString()).isEqualTo(inv.path("invoiceNumber").asString());
        long total = note.path("totalPaise").asLong();
        assertThat(total).isPositive().isLessThanOrEqualTo(inv.path("totalPaise").asLong());
        // W3-QA2-BE2-1, §3.14: the rupee amount the web shows, beside the paise it is computed from.
        assertThat(note.path("amount").decimalValue())
                .isEqualByComparingTo(java.math.BigDecimal.valueOf(total).movePointLeft(2));
        assertThat(note.path("taxablePaise").asLong() + note.path("cgstPaise").asLong()
                + note.path("sgstPaise").asLong() + note.path("igstPaise").asLong()).isEqualTo(total);
        // Same supply type as the invoice it credits.
        assertThat(note.path("igstPaise").asLong() > 0).isEqualTo(inv.path("igstPaise").asLong() > 0);
    }

    // ------------------------------------------------------------------------------------------ helpers

    static Map<String, Object> details(String gstin, String stateCode) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("legalName", "Kavya Rao Properties");
        d.put("gstin", gstin);
        d.put("addressLine1", "12 Residency Road");
        d.put("addressLine2", null);
        d.put("city", "27".equals(stateCode) ? "Pune" : "Bengaluru");
        d.put("stateCode", stateCode);
        d.put("pincode", "27".equals(stateCode) ? "411001" : "560025");
        return d;
    }

    static void assertAddsUp(JsonNode invoice) {
        assertThat(invoice.path("taxablePaise").asLong() + invoice.path("cgstPaise").asLong()
                + invoice.path("sgstPaise").asLong() + invoice.path("igstPaise").asLong())
                .isEqualTo(invoice.path("totalPaise").asLong());
    }

    private String buyAndPay(String code) {
        JsonNode checkout = checkout(buyer, code, null);
        assertThat(pay(CatalogueContractIT.gatewayOrderId(checkout)).path("fulfilled").asBoolean()).isTrue();
        return orderId(checkout);
    }

    private JsonNode invoice(String orderId) {
        ResponseEntity<JsonNode> r = get("/api/v1/orders/" + orderId + "/invoice", buyer, Role.OWNER);
        assertThat(r.getStatusCode().value()).as("invoice: %s", r.getBody()).isEqualTo(200);
        return r.getBody();
    }

    private JsonNode order(String orderId) {
        ResponseEntity<JsonNode> r = get("/api/v1/orders/" + orderId, buyer, Role.OWNER);
        assertThat(r.getStatusCode().value()).as("order: %s", r.getBody()).isEqualTo(200);
        return r.getBody();
    }

    private static String orderId(JsonNode checkout) {
        return checkout.path("orderId").asString();
    }

    private JsonNode checkout(UUID user, String code, UUID listing) {
        Map<String, Object> body = new HashMap<>();
        body.put("packageCode", code);
        if (listing != null) {
            body.put("listingId", listing.toString());
            body.put("propertyId", listing.toString());
        }
        ResponseEntity<JsonNode> r = http.post().uri("/api/v1/checkout")
                .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.user(user, Role.OWNER)))
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toEntity(JsonNode.class);
        assertThat(r.getStatusCode().value()).as("checkout: %s", r.getBody()).isEqualTo(201);
        return r.getBody();
    }

    private JsonNode pay(String gatewayOrderId) {
        String body = """
                {"id":"evt_%s","event":"payment.captured","payload":{"payment":{"entity":\
                {"id":"pay_%s","order_id":"%s"}}}}"""
                .formatted(UUID.randomUUID(), UUID.randomUUID().toString().substring(0, 12), gatewayOrderId);
        ResponseEntity<JsonNode> r = http.post().uri("/api/v1/payments/webhook")
                .contentType(MediaType.APPLICATION_JSON).header("X-Nivas-Signature", gateway.signForTesting(body))
                .body(body).retrieve().toEntity(JsonNode.class);
        assertThat(r.getStatusCode().value()).as("webhook: %s", r.getBody()).isEqualTo(200);
        return r.getBody();
    }

    private ResponseEntity<JsonNode> get(String path, UUID user, Role role) {
        return http.get().uri(path).header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.user(user, role)))
                .retrieve().toEntity(JsonNode.class);
    }

    private ResponseEntity<byte[]> bytes(String path, UUID user, Role role) {
        return http.get().uri(path).header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.user(user, role)))
                .retrieve().toEntity(byte[].class);
    }

    private ResponseEntity<JsonNode> put(String path, UUID user, Object body) {
        return http.put().uri(path)
                .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.user(user, Role.OWNER)))
                .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toEntity(JsonNode.class);
    }
}
