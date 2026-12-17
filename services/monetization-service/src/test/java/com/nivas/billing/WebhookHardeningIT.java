package com.nivas.billing;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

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
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.identity.Role;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * BE2-08: the payment webhook and checkout against abuse and double clicks.
 * A body over the cap is refused unread, a delivery with a bad signature is
 * kept only as hashes, an address sending too many of those is refused, a
 * capture for the wrong amount or currency is not fulfilled, and one
 * {@code Idempotency-Key} makes one order however often it is sent.
 */
@RequiresDocker
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({ Containers.Postgres.class, Containers.Kafka.class })
class WebhookHardeningIT {

    private static final String WEBHOOK = "/api/v1/payments/webhook";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    MockPaymentGateway gateway;

    RestClient http;

    @BeforeEach
    void setUp() {
        http = RestClient.builder()
                .baseUrl("http://localhost:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> {
                })
                .build();
    }

    // -- the size cap ----------------------------------------------------------

    @Test
    void aBodyOverTheCapIsRefusedAndNothingIsStored() throws Exception {
        UUID seller = UUID.randomUUID();
        JsonNode checkout = checkout(seller, Map.of("packageCode", "LISTING_5"), null).getBody();
        String event = "evt_big_" + UUID.randomUUID();
        // A genuine-looking, correctly signed capture padded to 1.5 MB.
        String body = """
                {"id":"%s","event":"payment.captured","padding":"%s","payload":{"payment":{"entity":\
                {"id":"pay_big","order_id":"%s"}}}}"""
                .formatted(event, "x".repeat(1_500_000), checkout.path("gatewayOrderId").asString());
        long eventsBefore = paymentEvents();

        // With a declared length...
        var declared = webhook(body, gateway.signForTesting(body), null);
        assertThat(declared.getStatusCode().value()).isEqualTo(413);
        assertThat(declared.getBody().path("code").asString()).isEqualTo("payload_too_large");

        // ...and streamed without one.
        HttpResponse<String> chunked = HttpClient.newHttpClient().send(HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + WEBHOOK))
                .header("Content-Type", "application/json")
                .header("X-Nivas-Signature", gateway.signForTesting(body))
                .POST(HttpRequest.BodyPublishers.ofInputStream(
                        () -> new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8))))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(chunked.statusCode()).isEqualTo(413);

        assertThat(paymentEvents()).isEqualTo(eventsBefore);
        assertThat(orderStatus(checkout)).isEqualTo("PENDING");
        assertThat(outbox(EventTypes.ORDER_PAID, seller)).isZero();
    }

    // -- bad signatures --------------------------------------------------------

    @Test
    void aDeliveryWithABadSignatureIsKeptOnlyAsHashes() throws Exception {
        UUID seller = UUID.randomUUID();
        JsonNode checkout = checkout(seller, Map.of("packageCode", "LISTING_5"), null).getBody();
        String event = "evt_forged_" + UUID.randomUUID();
        // Whatever a forger puts in the body must not end up in the database.
        String body = """
                {"id":"%s","event":"payment.captured","note":"call forger@example.com",\
                "payload":{"payment":{"entity":{"id":"pay_forged","order_id":"%s"}}}}"""
                .formatted(event, checkout.path("gatewayOrderId").asString());

        var forged = webhook(body, "0".repeat(64), "198.51.100." + (1 + (int) (Math.random() * 200)));
        // 401, so the provider retries a delivery made while a secret was rotated (BE2-19).
        assertThat(forged.getStatusCode().value()).isEqualTo(401);
        assertThat(forged.getBody().path("code").asString()).isEqualTo("invalid_signature");

        String hash = sha256(body);
        List<String> rows = jdbc.queryForList(
                "SELECT payload::text FROM payment_events WHERE event_id = ? AND NOT signature_valid",
                String.class, "rejected:" + hash);
        assertThat(rows).hasSize(1);
        JsonNode stored = objectMapper.readTree(rows.getFirst());
        assertThat(stored.path("bodySha256").asString()).isEqualTo(hash);
        assertThat(stored.path("bodyBytes").asInt()).isEqualTo(body.getBytes(StandardCharsets.UTF_8).length);
        assertThat(stored.path("signatureSha256").asString()).isEqualTo(sha256("0".repeat(64)));
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM payment_events
                WHERE payload::text LIKE '%forger@example.com%' OR event_id = ?
                """, Long.class, event)).isZero();
        assertThat(orderStatus(checkout)).isEqualTo("PENDING");
    }

    @Test
    void anAddressSendingTooManyBadSignaturesIsRefusedForAMinute() throws Exception {
        String ip = "203.0.113." + (1 + (int) (Math.random() * 250));
        String body = """
                {"id":"evt_flood_%s","event":"payment.captured","payload":{"payment":{"entity":\
                {"id":"pay_flood","order_id":"order_none"}}}}""".formatted(UUID.randomUUID());

        for (int i = 0; i < 30; i++) {
            assertThat(webhook(body, "0".repeat(64), ip).getStatusCode().value()).as("delivery %d", i)
                    .isEqualTo(401);
        }
        var refused = webhook(body, "0".repeat(64), ip);
        assertThat(refused.getStatusCode().value()).isEqualTo(429);
        assertThat(refused.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("60");
        assertThat(refused.getBody().path("code").asString()).isEqualTo("rate_limited");
        // Refused deliveries are not stored: the table cannot be flooded.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_events WHERE event_id = ?", Long.class,
                "rejected:" + sha256(body))).isEqualTo(30);

        // Another address is unaffected, and the provider's own deliveries still land.
        UUID seller = UUID.randomUUID();
        JsonNode checkout = checkout(seller, Map.of("packageCode", "LISTING_5"), null).getBody();
        String genuine = captured(checkout, 99_900, "INR");
        var paid = webhook(genuine, gateway.signForTesting(genuine), "203.0.113.251");
        assertThat(paid.getBody().path("fulfilled").asBoolean()).isTrue();
    }

    // -- encoded paths (RC-BE-SECURITY-2) ----------------------------------------

    /**
     * The handler mapping and the security rules decode the path, so the intake filter must too: an encoded
     * spelling of the webhook path gets the same size cap and bad-signature limit, and is otherwise handled
     * like the plain path.
     */
    @Test
    void anEncodedWebhookPathGetsTheSameCapAndLimit() {
        for (String path : List.of("/api/v1/payments/%77ebhook", "/api/v1/%70ayments/webhoo%6B")) {
            String big = """
                    {"id":"evt_enc_big_%s","event":"payment.captured","padding":"%s"}"""
                    .formatted(UUID.randomUUID(), "x".repeat(200_000));
            var tooBig = webhookAt(path, big, "0".repeat(64), null);
            assertThat(tooBig.getStatusCode().value()).as(path).isEqualTo(413);
            assertThat(tooBig.getBody().path("code").asString()).as(path).isEqualTo("payload_too_large");

            String ip = "198.51.100." + (1 + (int) (Math.random() * 250));
            String body = """
                    {"id":"evt_enc_%s","event":"payment.captured","payload":{"payment":{"entity":\
                    {"id":"pay_enc","order_id":"order_none"}}}}""".formatted(UUID.randomUUID());
            for (int i = 0; i < 30; i++) {
                var forged = webhookAt(path, body, "0".repeat(64), ip);
                assertThat(forged.getStatusCode().value()).as("%s delivery %d", path, i).isEqualTo(401);
                assertThat(forged.getBody().path("code").asString()).as(path).isEqualTo("invalid_signature");
            }
            var refused = webhookAt(path, body, "0".repeat(64), ip);
            assertThat(refused.getStatusCode().value()).as(path).isEqualTo(429);
            assertThat(refused.getBody().path("code").asString()).as(path).isEqualTo("rate_limited");
        }

        UUID seller = UUID.randomUUID();
        JsonNode checkout = checkout(seller, Map.of("packageCode", "LISTING_5"), null).getBody();
        String genuine = captured(checkout, 99_900, "INR");
        var paid = webhookAt("/api/v1/payments/%77ebhook", genuine, gateway.signForTesting(genuine), null);
        assertThat(paid.getStatusCode().value()).isEqualTo(200);
        assertThat(paid.getBody().path("fulfilled").asBoolean()).isTrue();
    }

    // -- amount and currency ----------------------------------------------------

    @Test
    void aCaptureForADifferentAmountIsNotFulfilled() {
        UUID seller = UUID.randomUUID();
        JsonNode checkout = checkout(seller, Map.of("packageCode", "LISTING_5"), null).getBody();
        assertThat(checkout.path("amountPaise").asLong()).isEqualTo(99_900);

        String body = captured(checkout, 100, "INR");
        var response = webhook(body, gateway.signForTesting(body), null);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody().path("fulfilled").asBoolean()).isFalse();

        JsonNode order = order(checkout, seller);
        assertThat(order.path("status").asString()).isEqualTo("FAILED");
        assertThat(order.path("failureReason").asString()).isEqualTo("amount_mismatch");
        assertThat(outbox(EventTypes.ORDER_PAID, seller)).isZero();
        assertThat(entitlement(seller)).isNotEqualTo("LISTING_5");
        // Recorded for a person to look at, with what was captured.
        assertThat(jdbc.queryForObject("""
                SELECT processing_error FROM payment_events WHERE payload::text LIKE ? AND signature_valid
                """, String.class, "%" + checkout.path("gatewayOrderId").asString() + "%"))
                .contains("100 INR").contains("99900 INR");
    }

    @Test
    void aCaptureInAnotherCurrencyIsNotFulfilled() {
        UUID seller = UUID.randomUUID();
        JsonNode checkout = checkout(seller, Map.of("packageCode", "LISTING_5"), null).getBody();

        String body = captured(checkout, 99_900, "USD");
        assertThat(webhook(body, gateway.signForTesting(body), null).getBody().path("fulfilled").asBoolean())
                .isFalse();
        assertThat(order(checkout, seller).path("status").asString()).isEqualTo("FAILED");
        assertThat(outbox(EventTypes.ORDER_PAID, seller)).isZero();

        // The right amount in the right currency is the control case.
        UUID other = UUID.randomUUID();
        JsonNode second = checkout(other, Map.of("packageCode", "LISTING_5"), null).getBody();
        String good = captured(second, 99_900, "INR");
        assertThat(webhook(good, gateway.signForTesting(good), null).getBody().path("fulfilled").asBoolean())
                .isTrue();
        assertThat(entitlement(other)).isEqualTo("LISTING_5");
    }

    // -- Idempotency-Key ----------------------------------------------------------

    @Test
    void threeCheckoutsWithOneKeyMakeOneOrder() throws Exception {
        UUID buyer = UUID.randomUUID();
        String key = "chk-" + UUID.randomUUID();
        Map<String, String> body = Map.of("packageCode", "LISTING_5");

        List<ResponseEntity<JsonNode>> responses = runTogether(List.of(
                () -> checkout(buyer, body, key), () -> checkout(buyer, body, key), () -> checkout(buyer, body, key)));

        for (var response : responses) {
            assertThat(response.getStatusCode().value()).as("%s", response.getBody()).isEqualTo(201);
        }
        assertThat(responses).extracting(r -> r.getBody().path("orderId").asString()).containsOnly(
                responses.getFirst().getBody().path("orderId").asString());
        assertThat(responses).extracting(r -> r.getBody().path("gatewayOrderId").asString()).containsOnly(
                responses.getFirst().getBody().path("gatewayOrderId").asString());
        assertThat(responses.getFirst().getBody().path("publicKey").asString()).isNotBlank();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM orders WHERE user_id = ?", Long.class, buyer))
                .isEqualTo(1);

        // The same key for something else is a mistake the client must hear about.
        var reused = checkout(buyer, Map.of("packageCode", "LISTING_25"), key);
        assertThat(reused.getStatusCode().value()).isEqualTo(409);
        assertThat(reused.getBody().path("code").asString()).isEqualTo("idempotency_key_reused");

        // Keys belong to a buyer: another buyer's same key is a new order.
        UUID other = UUID.randomUUID();
        assertThat(checkout(other, body, key).getStatusCode().value()).isEqualTo(201);

        // Without a key, every checkout is its own order, as before.
        checkout(buyer, body, null);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM orders WHERE user_id = ?", Long.class, buyer))
                .isEqualTo(2);
    }

    @Test
    void aMalformedKeyIsRefused() {
        UUID buyer = UUID.randomUUID();
        var refused = checkout(buyer, Map.of("packageCode", "LISTING_5"), "has spaces; and = signs");
        assertThat(refused.getStatusCode().value()).isEqualTo(400);
        assertThat(checkout(buyer, Map.of("packageCode", "LISTING_5"), "k".repeat(81)).getStatusCode().value())
                .isEqualTo(400);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM orders WHERE user_id = ?", Long.class, buyer))
                .isZero();
    }

    // -- helpers -------------------------------------------------------------

    private ResponseEntity<JsonNode> checkout(UUID user, Map<String, ?> body, String idempotencyKey) {
        var request = http.post().uri("/api/v1/checkout")
                .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.user(user, Role.OWNER)))
                .contentType(MediaType.APPLICATION_JSON);
        if (idempotencyKey != null) {
            request = request.header("Idempotency-Key", idempotencyKey);
        }
        return request.body(body).retrieve().toEntity(JsonNode.class);
    }

    private static String captured(JsonNode checkout, long amountPaise, String currency) {
        return """
                {"id":"evt_%s","event":"payment.captured","payload":{"payment":{"entity":\
                {"id":"pay_%s","order_id":"%s","amount":%d,"currency":"%s"}}}}"""
                .formatted(UUID.randomUUID(), UUID.randomUUID().toString().substring(0, 12),
                        checkout.path("gatewayOrderId").asString(), amountPaise, currency);
    }

    /** Posts to an already-encoded path, sent exactly as given. */
    private ResponseEntity<JsonNode> webhookAt(String encodedPath, String body, String signature,
            String forwardedFor) {
        var request = http.post().uri(URI.create("http://localhost:" + port + encodedPath))
                .contentType(MediaType.APPLICATION_JSON).header("X-Nivas-Signature", signature);
        if (forwardedFor != null) {
            request = request.header("X-Forwarded-For", forwardedFor);
        }
        return request.body(body).retrieve().toEntity(JsonNode.class);
    }

    private ResponseEntity<JsonNode> webhook(String body, String signature, String forwardedFor) {
        var request = http.post().uri(WEBHOOK).contentType(MediaType.APPLICATION_JSON);
        if (signature != null) {
            request = request.header("X-Nivas-Signature", signature);
        }
        if (forwardedFor != null) {
            request = request.header("X-Forwarded-For", forwardedFor);
        }
        return request.body(body).retrieve().toEntity(JsonNode.class);
    }

    private JsonNode order(JsonNode checkout, UUID user) {
        return http.get().uri("/api/v1/orders/" + checkout.path("orderId").asString())
                .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.user(user, Role.OWNER)))
                .retrieve().toEntity(JsonNode.class).getBody();
    }

    private String orderStatus(JsonNode checkout) {
        return jdbc.queryForObject("SELECT status FROM orders WHERE id = ?::uuid", String.class,
                checkout.path("orderId").asString());
    }

    private String entitlement(UUID user) {
        return http.get().uri("/api/v1/me/entitlements")
                .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.user(user, Role.OWNER)))
                .retrieve().toEntity(JsonNode.class).getBody().path("packageCode").asString();
    }

    private long paymentEvents() {
        return jdbc.queryForObject("SELECT count(*) FROM payment_events", Long.class);
    }

    private long outbox(String type, UUID user) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE event_type = ? AND aggregate_id = ?",
                Long.class, type, user.toString());
    }

    private static String sha256(String text) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(text.getBytes(StandardCharsets.UTF_8)));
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
