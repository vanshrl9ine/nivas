package com.nivas.contract;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.InvocationInterceptor;
import org.junit.jupiter.api.extension.ReflectiveInvocationContext;
import org.opentest4j.TestAbortedException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.util.ClassUtils;
import org.springframework.web.client.RestClient;

import com.nivas.contracts.identity.Role;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Launch contract for checkout through a real payment gateway adapter (backlog §3.14, BE2-19; QA1-E, written red
 * first).
 *
 * <p>Razorpay is an in-process stand-in for the Orders API (Basic auth checked), and the webhook is signed the way
 * Razorpay signs it: HMAC-SHA256 hex of the raw body in {@code X-Razorpay-Signature}, idempotency by
 * {@code X-Razorpay-Event-Id}. Keys and secrets are the DEC-29 development values, never real ones. Until the
 * adapter exists the service keeps the mock gateway (it would not start otherwise), so these tests stay PENDING.
 */
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({ Containers.Postgres.class, Containers.Kafka.class })
@RequiresDocker
@ExtendWith(CheckoutGatewayContractIT.Pending.class)
class CheckoutGatewayContractIT {

    static final ObjectMapper JSON = new ObjectMapper();
    static final String KEY_ID = "rzp_test_devonlystub01";
    static final String KEY_SECRET = "dev-only-razorpay-key-secret-change-me";
    static final String WEBHOOK_SECRET = "dev-only-razorpay-webhook-secret-change-me";
    static final Razorpay RAZORPAY = Razorpay.start();

    @DynamicPropertySource
    static void gateway(DynamicPropertyRegistry r) {
        boolean adapter = ClassUtils.isPresent("com.nivas.billing.gateway.RazorpayPaymentGateway",
                CheckoutGatewayContractIT.class.getClassLoader());
        r.add("nivas.payments.gateway", () -> adapter ? "razorpay" : "mock");
        r.add("NIVAS_PAYMENT_GATEWAY", () -> adapter ? "razorpay" : "mock");
        r.add("NIVAS_PAID_PLANS_ENABLED", () -> "true");
        r.add("NIVAS_RAZORPAY_KEY_ID", () -> KEY_ID);
        r.add("NIVAS_RAZORPAY_KEY_SECRET", () -> KEY_SECRET);
        r.add("NIVAS_RAZORPAY_WEBHOOK_SECRET", () -> WEBHOOK_SECRET);
        r.add("NIVAS_RAZORPAY_BASE_URL", RAZORPAY::url);
    }

    @AfterAll
    static void stop() {
        RAZORPAY.server.stop(0);
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    RestClient http;
    UUID seller;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { })
                .build();
        seller = UUID.randomUUID();
    }

    /** UAT-179: checkout creates a Razorpay order in paise and returns the gateway block, never a secret. */
    @Test
    void checkoutCreatesAGatewayOrder() {
        ResponseEntity<String> r = checkout();
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(201);
        JsonNode b = JSON.readTree(r.getBody());
        assertThat(b.get("status").asString()).isEqualTo("PENDING");
        assertThat(b.get("currency").asString()).isEqualTo("INR");
        JsonNode g = b.get("gateway");
        assertThat(g.get("name").asString()).isEqualTo("razorpay");
        assertThat(g.get("keyId").asString()).isEqualTo(KEY_ID);
        assertThat(g.get("gatewayOrderId").asString()).startsWith("order_");
        assertThat(g.get("amountPaise").asLong()).isEqualTo(Math.round(b.get("amount").asDouble() * 100));
        assertThat(r.getBody()).doesNotContain(KEY_SECRET).doesNotContain(WEBHOOK_SECRET);

        JsonNode created = RAZORPAY.order(g.get("gatewayOrderId").asString());
        assertThat(created.get("amount").asLong()).isEqualTo(g.get("amountPaise").asLong());
        assertThat(created.get("authorization").asString())
                .isEqualTo("Basic " + Base64.getEncoder().encodeToString((KEY_ID + ":" + KEY_SECRET).getBytes()));
    }

    /** UAT-180: a correctly signed capture marks the order PAID once; a replayed event changes nothing. */
    @Test
    void signedCaptureFulfilsExactlyOnce() {
        JsonNode b = JSON.readTree(checkout().getBody());
        String orderId = b.get("orderId").asString();
        JsonNode g = b.get("gateway");
        String body = captured(g.get("gatewayOrderId").asString(), g.get("amountPaise").asLong(), "INR");
        String eventId = "evt_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);

        assertThat(webhook(body, sign(body), eventId).getStatusCode().value()).isEqualTo(200);
        assertThat(orderStatus(orderId)).isEqualTo("PAID");
        long paidEvents = paidEvents(orderId);
        assertThat(paidEvents).isEqualTo(1);

        assertThat(webhook(body, sign(body), eventId).getStatusCode().value()).isEqualTo(200);
        assertThat(paidEvents(orderId)).as("replay fulfils nothing").isEqualTo(1);
    }

    /** UAT-181: a forged signature is refused and fulfils nothing. */
    @Test
    void badSignatureFulfilsNothing() {
        JsonNode b = JSON.readTree(checkout().getBody());
        JsonNode g = b.get("gateway");
        String body = captured(g.get("gatewayOrderId").asString(), g.get("amountPaise").asLong(), "INR");
        String forged = HexFormat.of().formatHex(new byte[32]);
        ResponseEntity<String> r = webhook(body, forged, "evt_forged" + System.nanoTime());
        assertThat(r.getStatusCode().value()).isBetween(400, 401);
        assertThat(orderStatus(b.get("orderId").asString())).isEqualTo("PENDING");
    }

    /** UAT-181: a capture for the wrong amount or currency is not fulfilled even when signed. */
    @Test
    void wrongAmountOrCurrencyFulfilsNothing() {
        JsonNode b = JSON.readTree(checkout().getBody());
        JsonNode g = b.get("gateway");
        String cheap = captured(g.get("gatewayOrderId").asString(), 100, "INR");
        webhook(cheap, sign(cheap), "evt_cheap" + System.nanoTime());
        String dollars = captured(g.get("gatewayOrderId").asString(), g.get("amountPaise").asLong(), "USD");
        webhook(dollars, sign(dollars), "evt_usd" + System.nanoTime());
        assertThat(orderStatus(b.get("orderId").asString())).isNotEqualTo("PAID");
    }

    /** §3.14: webhook bodies above 64 KB are refused before parsing. */
    @Test
    void oversizedWebhookIs413() {
        String body = "{\"event\":\"payment.captured\",\"padding\":\"" + "x".repeat(70 * 1024) + "\"}";
        assertThat(webhook(body, sign(body), "evt_big" + System.nanoTime()).getStatusCode().value()).isEqualTo(413);
    }

    // ------------------------------------------------------------------------------------------ helpers

    private ResponseEntity<String> checkout() {
        return http.post().uri("/api/v1/checkout")
                .header("Authorization", TestTokens.bearer(TestTokens.user(seller, Role.OWNER)))
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .body(Map.of("packageCode", "LISTING_5")).retrieve().toEntity(String.class);
    }

    private ResponseEntity<String> webhook(String body, String signature, String eventId) {
        return http.post().uri("/api/v1/payments/webhook").contentType(MediaType.APPLICATION_JSON)
                .header("X-Razorpay-Signature", signature).header("X-Razorpay-Event-Id", eventId)
                .body(body.getBytes(StandardCharsets.UTF_8)).retrieve().toEntity(String.class);
    }

    private String orderStatus(String orderId) {
        JsonNode order = http.get().uri("/api/v1/orders/{id}", orderId)
                .header("Authorization", TestTokens.bearer(TestTokens.user(seller, Role.OWNER)))
                .retrieve().body(JsonNode.class);
        return order == null ? null : order.path("status").asString(null);
    }

    private long paidEvents(String orderId) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE event_type = 'billing.order-paid'"
                + " AND payload::text LIKE ?", Long.class, "%" + orderId + "%");
    }

    private static String captured(String gatewayOrderId, long amountPaise, String currency) {
        String payment = "pay_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
        return """
                {"entity":"event","event":"payment.captured","contains":["payment"],"payload":{"payment":{"entity":\
                {"id":"%s","entity":"payment","amount":%d,"currency":"%s","status":"captured","order_id":"%s",\
                "method":"upi","captured":true}}},"created_at":%d}"""
                .formatted(payment, amountPaise, currency, gatewayOrderId, System.currentTimeMillis() / 1000);
    }

    static String sign(String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(WEBHOOK_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Razorpay Orders API stand-in: creates orders (Basic auth required), lists none of their payments. */
    static final class Razorpay {
        final HttpServer server;
        final List<JsonNode> orders = new CopyOnWriteArrayList<>();

        private Razorpay(HttpServer server) {
            this.server = server;
        }

        static Razorpay start() {
            try {
                HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                Razorpay r = new Razorpay(s);
                s.createContext("/", r::handle);
                s.start();
                return r;
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        JsonNode order(String id) {
            return orders.stream().filter(o -> id.equals(o.path("id").asString(""))).findFirst()
                    .orElseThrow(() -> new AssertionError("no Razorpay order " + id));
        }

        private void handle(HttpExchange ex) throws IOException {
            String path = ex.getRequestURI().getPath();
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            String expected = "Basic " + Base64.getEncoder().encodeToString((KEY_ID + ":" + KEY_SECRET).getBytes());
            byte[] in = ex.getRequestBody().readAllBytes();
            int status = 200;
            String json;
            if (!expected.equals(auth)) {
                status = 401;
                json = "{\"error\":{\"code\":\"BAD_REQUEST_ERROR\",\"description\":\"Authentication failed\"}}";
            } else if ("POST".equals(ex.getRequestMethod()) && path.equals("/v1/orders")) {
                JsonNode req = JSON.readTree(new String(in, StandardCharsets.UTF_8));
                String id = "order_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
                json = "{\"id\":\"" + id + "\",\"entity\":\"order\",\"amount\":" + req.path("amount").asLong()
                        + ",\"amount_paid\":0,\"amount_due\":" + req.path("amount").asLong() + ",\"currency\":\""
                        + req.path("currency").asString("INR") + "\",\"receipt\":\"" + req.path("receipt").asString("")
                        + "\",\"status\":\"created\",\"attempts\":0,\"created_at\":" + System.currentTimeMillis() / 1000
                        + "}";
                var node = (tools.jackson.databind.node.ObjectNode) JSON.readTree(json);
                node.put("authorization", auth);
                orders.add(node);
            } else if (path.matches("/v1/orders/[^/]+/payments")) {
                json = "{\"entity\":\"collection\",\"count\":0,\"items\":[]}";
            } else if (path.matches("/v1/orders/[^/]+")) {
                String id = path.substring("/v1/orders/".length());
                json = orders.stream().filter(o -> id.equals(o.path("id").asString(""))).findFirst()
                        .map(JsonNode::toString).orElse(null);
                if (json == null) {
                    status = 404;
                    json = "{\"error\":{\"code\":\"BAD_REQUEST_ERROR\",\"description\":\"The id provided does not exist\"}}";
                }
            } else {
                status = 404;
                json = "{\"error\":{\"code\":\"BAD_REQUEST_ERROR\",\"description\":\"not found\"}}";
            }
            byte[] out = json.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        }
    }

    /** Red-first contract tests (QA1-E, DEC-33): see scripts/contract/it-pending.properties. */
    static final class Pending implements InvocationInterceptor {

        private static final Properties LIST = load();
        private static final boolean STRICT = Boolean.parseBoolean(System.getProperty("nivas.pending.strict",
                String.valueOf(System.getenv("NIVAS_PENDING_STRICT"))));

        @Override
        public void interceptTestMethod(Invocation<Void> invocation, ReflectiveInvocationContext<Method> call,
                ExtensionContext context) throws Throwable {
            String id = context.getRequiredTestClass().getSimpleName() + "." + context.getRequiredTestMethod().getName();
            String ticket = waitingOn(id);
            if (ticket == null) {
                invocation.proceed();
                return;
            }
            try {
                invocation.proceed();
            } catch (TestAbortedException e) {
                throw e;
            } catch (AssertionError | RuntimeException e) {
                if (STRICT) {
                    throw e;
                }
                String why = String.valueOf(e.getMessage()).replaceAll("\\s+", " ");
                throw new TestAbortedException("PENDING " + id + " waiting on " + ticket + ": "
                        + why.substring(0, Math.min(400, why.length())), e);
            }
            String fixed = "FIXED " + id + " passes but is listed as waiting on " + ticket
                    + ": delete its line in scripts/contract/it-pending.properties";
            if (STRICT) {
                throw new AssertionError(fixed);
            }
            System.out.println(fixed);
        }

        static String waitingOn(String id) {
            String best = null;
            for (String key : LIST.stringPropertyNames()) {
                boolean match = key.equals(id) || (key.endsWith("*") && id.startsWith(key.substring(0, key.length() - 1)));
                if (match && (best == null || key.length() > best.length())) {
                    best = key;
                }
            }
            return best == null ? null : LIST.getProperty(best);
        }

        private static Properties load() {
            Properties p = new Properties();
            for (Path dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
                Path file = dir.resolve("scripts/contract/it-pending.properties");
                if (Files.isRegularFile(file)) {
                    try (var in = Files.newBufferedReader(file)) {
                        p.load(in);
                    } catch (java.io.IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                    break;
                }
            }
            return p;
        }
    }
}
