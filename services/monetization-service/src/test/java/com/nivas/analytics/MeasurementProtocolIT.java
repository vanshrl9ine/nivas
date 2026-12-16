package com.nivas.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

import com.nivas.billing.gateway.MockPaymentGateway;
import com.nivas.contracts.identity.Role;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The server-side GA4 purchase (BE2-26, F-36, UAT-235) against a stand-in for
 * GA's {@code /mp/collect}: one request per paid order, none for a replayed
 * webhook or an order without a consented client id, and the API secret never
 * in the logs, even when a post times out and the client's error names the
 * URL. The switched-off default is in {@code MeasurementProtocolOffIT}.
 */
@RequiresDocker
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "nivas.analytics.ga-mp.enabled=true",
        "nivas.analytics.ga-mp.measurement-id=G-TEST0001",
        "nivas.analytics.ga-mp.api-secret=" + MeasurementProtocolIT.SECRET,
        "nivas.analytics.ga-mp.poll-interval=PT0.2S" })
@ActiveProfiles("test")
@Import({ Containers.Postgres.class, Containers.Kafka.class })
class MeasurementProtocolIT {

    static final String SECRET = "mp-secret-never-logged-3f9a";
    private static final String CLIENT_ID = "1234567890.1765000000";
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Every purchase GA's stand-in accepted: its query string and body. */
    private static final List<Map.Entry<String, JsonNode>> RECEIVED = new CopyOnWriteArrayList<>();
    /** transaction_id → how the stand-in answers that purchase's next post: "500" or "slow". */
    private static final Map<String, String> NEXT_ANSWER = new ConcurrentHashMap<>();
    private static final HttpServer GA = ga();

    @DynamicPropertySource
    static void gaUrl(DynamicPropertyRegistry registry) {
        registry.add("nivas.analytics.ga-mp.base-url", () -> "http://localhost:" + GA.getAddress().getPort());
    }

    @AfterAll
    static void stopGa() {
        GA.stop(0);
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MockPaymentGateway gateway;

    @Autowired
    MeasurementProtocolSender sender;

    RestClient http;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> { })
                .build();
    }

    @Test
    void aPaidOrderIsSentOnceAndAReplayedWebhookSendsNothingMore() throws InterruptedException {
        UUID buyer = UUID.randomUUID();
        JsonNode checkout = checkout(buyer, Map.of("gaClientId", CLIENT_ID));
        String orderId = checkout.path("orderId").asString();
        String webhook = pay(checkout);

        await().atMost(Duration.ofSeconds(15)).until(() -> sentFor(orderId).size() == 1);
        Map.Entry<String, JsonNode> request = sentFor(orderId).getFirst();
        assertThat(request.getKey()).contains("measurement_id=G-TEST0001").contains("api_secret=" + SECRET);
        JsonNode body = request.getValue();
        assertThat(body.path("client_id").asString()).isEqualTo(CLIENT_ID);
        JsonNode event = body.path("events").get(0);
        assertThat(event.path("name").asString()).isEqualTo("purchase");
        JsonNode params = event.path("params");
        assertThat(params.path("transaction_id").asString()).isEqualTo(orderId);
        assertThat(params.path("currency").asString()).isEqualTo("INR");
        long amountPaise = jdbc.queryForObject("SELECT amount_paise FROM orders WHERE id = ?::uuid", Long.class,
                orderId);
        assertThat(params.path("value").decimalValue().movePointRight(2).longValueExact()).isEqualTo(amountPaise);
        assertThat(params.path("items").get(0).path("item_id").asString()).isEqualTo("LISTING_5");
        assertThat(params.path("items").get(0).path("quantity").asInt()).isEqualTo(1);
        // Nothing about the buyer but GA's own id.
        assertThat(body.toString()).doesNotContain(buyer.toString());

        // The provider sends the same event again: not fulfilled twice, not sent twice.
        ResponseEntity<JsonNode> replay = webhook(webhook);
        assertThat(replay.getStatusCode().is2xxSuccessful()).as("%s", replay.getBody()).isTrue();
        assertThat(replay.getBody().path("fulfilled").asBoolean()).isFalse();
        sender.sendDue();
        Thread.sleep(1000);
        assertThat(sentFor(orderId)).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ga_purchases WHERE order_id = ?::uuid", Long.class,
                orderId)).isEqualTo(1);
    }

    @Test
    void withoutAConsentedClientIdNothingIsQueued() {
        JsonNode none = checkout(UUID.randomUUID(), null);
        pay(none);
        // Not GA's shape (here, an email address): ignored, stored nowhere, sent nowhere.
        JsonNode bad = checkout(UUID.randomUUID(), Map.of("gaClientId", "someone@example.com"));
        pay(bad);
        for (JsonNode order : List.of(none, bad)) {
            String orderId = order.path("orderId").asString();
            assertThat(jdbc.queryForObject("SELECT ga_client_id FROM orders WHERE id = ?::uuid", String.class,
                    orderId)).isNull();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM ga_purchases WHERE order_id = ?::uuid",
                    Long.class, orderId)).isZero();
        }
    }

    @Test
    void aFailedPostIsRetriedAndTheSecretIsNeverLogged(CapturedOutput output) {
        JsonNode refused = checkout(UUID.randomUUID(), Map.of("gaClientId", CLIENT_ID));
        String refusedId = refused.path("orderId").asString();
        NEXT_ANSWER.put(refusedId, "500");
        JsonNode slow = checkout(UUID.randomUUID(), Map.of("gaClientId", CLIENT_ID));
        String slowId = slow.path("orderId").asString();
        // Slower than the sender's read timeout: the client's error names the whole URL.
        NEXT_ANSWER.put(slowId, "slow");
        pay(refused);
        pay(slow);

        await().atMost(Duration.ofSeconds(30)).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM ga_purchases WHERE order_id IN (?::uuid, ?::uuid) AND sent_at IS NOT NULL",
                Long.class, refusedId, slowId) == 2);
        assertThat(jdbc.queryForObject("SELECT attempts FROM ga_purchases WHERE order_id = ?::uuid",
                Integer.class, refusedId)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT attempts FROM ga_purchases WHERE order_id = ?::uuid",
                Integer.class, slowId)).isEqualTo(2);
        assertThat(output.getAll()).contains("refused with HTTP 500").contains("not sent")
                .doesNotContain(SECRET);
    }

    private List<Map.Entry<String, JsonNode>> sentFor(String orderId) {
        return RECEIVED.stream()
                .filter(r -> orderId.equals(r.getValue().path("events").path(0).path("params")
                        .path("transaction_id").asString()))
                .toList();
    }

    private JsonNode checkout(UUID buyer, Map<String, Object> analytics) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("packageCode", "LISTING_5");
        if (analytics != null) {
            body.put("analytics", analytics);
        }
        ResponseEntity<JsonNode> checkout = http.post().uri("/api/v1/checkout")
                .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.user(buyer, Role.OWNER)))
                .contentType(MediaType.APPLICATION_JSON).body(body)
                .retrieve().toEntity(JsonNode.class);
        assertThat(checkout.getStatusCode().value()).as("%s", checkout.getBody()).isEqualTo(201);
        return checkout.getBody();
    }

    /** @return the webhook body, to replay */
    private String pay(JsonNode checkout) {
        String body = """
                {"id":"evt_%s","event":"payment.captured","payload":{"payment":{"entity":\
                {"id":"pay_%s","order_id":"%s"}}}}"""
                .formatted(UUID.randomUUID(), UUID.randomUUID().toString().substring(0, 12),
                        checkout.path("gateway").path("gatewayOrderId").asString());
        ResponseEntity<JsonNode> paid = webhook(body);
        assertThat(paid.getBody().path("fulfilled").asBoolean()).as("%s", paid.getBody()).isTrue();
        return body;
    }

    private ResponseEntity<JsonNode> webhook(String body) {
        return http.post().uri("/api/v1/payments/webhook")
                .contentType(MediaType.APPLICATION_JSON).header("X-Nivas-Signature", gateway.signForTesting(body))
                .body(body).retrieve().toEntity(JsonNode.class);
    }

    private static HttpServer ga() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.setExecutor(Executors.newFixedThreadPool(4));
            server.createContext("/mp/collect", MeasurementProtocolIT::collect);
            server.start();
            return server;
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static void collect(HttpExchange exchange) throws IOException {
        JsonNode body = JSON.readTree(exchange.getRequestBody().readAllBytes());
        String transaction = body.path("events").path(0).path("params").path("transaction_id").asString();
        String answer = NEXT_ANSWER.remove(transaction);
        if ("slow".equals(answer)) {
            try {
                Thread.sleep(4500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            respond(exchange, 204);
            return;
        }
        if ("500".equals(answer)) {
            respond(exchange, 500);
            return;
        }
        RECEIVED.add(Map.entry(exchange.getRequestURI().getRawQuery(), body));
        // GA answers 2xx with no body, whatever it thought of the event.
        respond(exchange, 204);
    }

    private static void respond(HttpExchange exchange, int status) throws IOException {
        exchange.sendResponseHeaders(status, -1);
        try (OutputStream out = exchange.getResponseBody()) {
            out.flush();
        }
        exchange.close();
    }
}
