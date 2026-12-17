package com.nivas.billing.gateway;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import com.nivas.config.RazorpayProperties;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Razorpay (tech-design §A5.3, BE2-19), selected with
 * {@code nivas.payments.gateway=razorpay}.
 *
 * <p>The buyer pays in Razorpay Standard Checkout, so card data never reaches
 * Nivas. This adapter creates the provider order, verifies webhook and
 * checkout signatures (HMAC-SHA256 hex, compared in constant time), reads an
 * order's payments for reconciliation, and refunds.
 *
 * <p>The key secret is used for Basic auth and the checkout signature only. It
 * is never logged: errors are reported with the HTTP status and the path, not
 * with the request.
 */
@Component
@ConditionalOnProperty(name = "nivas.payments.gateway", havingValue = "razorpay")
public class RazorpayPaymentGateway implements PaymentGateway {

    private static final Logger log = LoggerFactory.getLogger(RazorpayPaymentGateway.class);

    public static final String NAME = "razorpay";
    public static final String SIGNATURE_HEADER = "X-Razorpay-Signature";
    public static final String EVENT_ID_HEADER = "X-Razorpay-Event-Id";

    private final RazorpayProperties properties;
    private final ObjectMapper objectMapper;
    private final RestClient http;

    public RazorpayPaymentGateway(RazorpayProperties properties, ObjectMapper objectMapper) {
        if (blank(properties.keyId()) || blank(properties.keySecret()) || blank(properties.webhookSecret())) {
            throw new IllegalStateException("nivas.payments.gateway=razorpay needs NIVAS_RAZORPAY_KEY_ID, "
                    + "NIVAS_RAZORPAY_KEY_SECRET and NIVAS_RAZORPAY_WEBHOOK_SECRET");
        }
        this.properties = properties;
        this.objectMapper = objectMapper;
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(properties.connectTimeout())
                .build());
        factory.setReadTimeout(properties.readTimeout());
        this.http = RestClient.builder()
                .baseUrl(properties.baseUrl())
                .requestFactory(factory)
                .defaultHeaders(headers -> headers.setBasicAuth(properties.keyId(), properties.keySecret(),
                        StandardCharsets.UTF_8))
                .build();
        log.info("Using the Razorpay payment gateway at {} with key {}", properties.baseUrl(), properties.keyId());
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String publicKey() {
        return properties.keyId();
    }

    @Override
    public String signatureHeader() {
        return SIGNATURE_HEADER;
    }

    @Override
    public GatewayOrder createOrder(String reference, long amountPaise, String currency, String description) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount", amountPaise);
        body.put("currency", currency);
        body.put("receipt", reference);
        body.put("notes", Map.of("orderId", reference));
        JsonNode created = call("POST /v1/orders", () -> http.post().uri("/v1/orders")
                .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().body(String.class));
        String id = text(created, "id");
        if (id == null) {
            throw new GatewayException("Razorpay answered POST /v1/orders without an order id");
        }
        return new GatewayOrder(id, publicKey(), amountPaise, currency);
    }

    @Override
    public boolean verifyWebhookSignature(String rawBody, String signatureHeader) {
        if (rawBody == null || signatureHeader == null) {
            return false;
        }
        return constantTimeEquals(hmacHex(rawBody, properties.webhookSecret()), signatureHeader);
    }

    @Override
    public boolean verifyCheckoutSignature(String gatewayOrderId, String gatewayPaymentId, String signature) {
        if (gatewayOrderId == null || gatewayPaymentId == null || signature == null) {
            return false;
        }
        return constantTimeEquals(hmacHex(gatewayOrderId + "|" + gatewayPaymentId, properties.keySecret()),
                signature);
    }

    @Override
    public Optional<WebhookEvent> parseWebhook(String rawBody) {
        return parseWebhook(rawBody, new HttpHeaders());
    }

    /**
     * {@code payment.captured} and {@code order.paid} are captures;
     * {@code payment.failed} keeps only Razorpay's {@code error_reason} code.
     * The event id is {@code X-Razorpay-Event-Id}; without one, a hash of the
     * body stands in, so a byte-identical redelivery is still a replay.
     */
    @Override
    public Optional<WebhookEvent> parseWebhook(String rawBody, HttpHeaders headers) {
        JsonNode root;
        try {
            root = objectMapper.readTree(rawBody);
        } catch (RuntimeException ex) {
            log.warn("Could not parse a Razorpay webhook body");
            return Optional.empty();
        }
        String type = root.path("event").asString("");
        boolean paid = type.equals("payment.captured") || type.equals("order.paid");
        if (!paid && !type.equals("payment.failed")) {
            return Optional.empty();
        }
        JsonNode payment = root.path("payload").path("payment").path("entity");
        String gatewayOrderId = text(payment, "order_id");
        if (gatewayOrderId == null) {
            gatewayOrderId = text(root.path("payload").path("order").path("entity"), "id");
        }
        String eventId = headers.getFirst(EVENT_ID_HEADER);
        if (eventId == null || eventId.isBlank() || eventId.length() > 100) {
            eventId = "body:" + sha256(rawBody);
        }
        return Optional.of(new WebhookEvent(
                eventId,
                type,
                gatewayOrderId,
                text(payment, "id"),
                paid,
                paid ? null : MockPaymentGateway.failureCode(payment),
                payment.path("amount").isNumber() ? payment.path("amount").asLong() : null,
                text(payment, "currency")));
    }

    @Override
    public List<GatewayPayment> fetchOrderPayments(String gatewayOrderId) {
        JsonNode collection = call("GET /v1/orders/{id}/payments", () -> http.get()
                .uri("/v1/orders/{id}/payments", gatewayOrderId).retrieve().body(String.class));
        List<GatewayPayment> payments = new ArrayList<>();
        for (JsonNode item : collection.path("items")) {
            payments.add(new GatewayPayment(text(item, "id"), text(item, "status"), item.path("amount").asLong(),
                    text(item, "currency"), text(item, "error_reason")));
        }
        return payments;
    }

    /**
     * Idempotent by {@code notes.reference}: the payment's refunds are listed
     * first, and one already made for this reference is answered instead of
     * refunding again.
     */
    @Override
    public String refund(String gatewayPaymentId, long amountPaise, String reference) {
        JsonNode existing = call("GET /v1/payments/{id}/refunds", () -> http.get()
                .uri("/v1/payments/{id}/refunds", gatewayPaymentId).retrieve().body(String.class));
        for (JsonNode item : existing.path("items")) {
            if (reference.equals(text(item.path("notes"), "reference"))) {
                log.info("Refund for reference {} already made on payment {}", reference, gatewayPaymentId);
                return text(item, "id");
            }
        }
        Map<String, Object> body = Map.of("amount", amountPaise, "notes", Map.of("reference", reference));
        JsonNode refund = call("POST /v1/payments/{id}/refund", () -> http.post()
                .uri("/v1/payments/{id}/refund", gatewayPaymentId)
                .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().body(String.class));
        String id = text(refund, "id");
        if (id == null) {
            throw new GatewayException("Razorpay answered a refund without a refund id");
        }
        return id;
    }

    // -- plumbing -------------------------------------------------------------

    /** Raised when Razorpay could not be reached or refused; never carries a secret. */
    public static class GatewayException extends RuntimeException {
        public GatewayException(String message) {
            super(message);
        }
    }

    private JsonNode call(String what, java.util.function.Supplier<String> request) {
        String body;
        try {
            body = request.get();
        } catch (RestClientException ex) {
            // The exception's own message can hold the response body; the
            // request (and its Authorization header) is never part of it.
            throw new GatewayException("Razorpay " + what + " failed: " + ex.getClass().getSimpleName());
        }
        try {
            return objectMapper.readTree(body == null ? "{}" : body);
        } catch (RuntimeException ex) {
            throw new GatewayException("Razorpay " + what + " answered something that is not JSON");
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() ? null : value.asString();
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static boolean constantTimeEquals(String expected, String actual) {
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                actual.trim().toLowerCase().getBytes(StandardCharsets.UTF_8));
    }

    static String hmacHex(String data, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException("Could not compute a Razorpay signature", ex);
        }
    }

    private static String sha256(String data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
