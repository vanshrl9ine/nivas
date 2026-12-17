package com.nivas.notification.whatsapp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;

import org.apache.kafka.clients.admin.NewTopic;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.NotificationRequested;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.events.UserChanged;
import com.nivas.contracts.identity.Role;
import com.nivas.messaging.EventCodec;
import com.nivas.notification.delivery.RecipientContacts;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * BE3-20 against a stub of the WhatsApp Cloud API, switched on: lead alerts
 * only to sellers who opted in, codes on WhatsApp within their own caps, the
 * signed status webhook, and a token that never reaches the log. (Switched
 * off, the default, a WhatsApp code is channel_unavailable: SmsProviderIT and
 * InternalOtpControllerTest.)
 */
@RequiresDocker
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "nivas.whatsapp.enabled=true",
        "nivas.whatsapp.phone-number-id=109876543210",
        "nivas.whatsapp.token=" + WhatsAppIT.TOKEN,
        "nivas.whatsapp.app-secret=" + WhatsAppIT.APP_SECRET,
        "nivas.whatsapp.templates=otp.sign_in=nivas_sign_in_code,otp.verify_phone=nivas_verify_code,"
                + "lead.new=nivas_new_enquiry:en_GB" })
@AutoConfigureMockMvc
@ActiveProfiles("test")
@ExtendWith(OutputCaptureExtension.class)
@Import({ Containers.Postgres.class, Containers.Redis.class, Containers.Kafka.class, WhatsAppIT.TopicsConfig.class })
class WhatsAppIT {

    @org.springframework.boot.test.web.server.LocalServerPort
    int port;

    static final String TOKEN = "wa-it-token-5e4d3c2b1a";
    static final String APP_SECRET = "wa-it-app-secret-0a1b2c";
    private static final String SERVICE = TestTokens.bearer(TestTokens.service("otp-service"));
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** What the API stub was asked, oldest first. */
    private static final List<Sent> SENT = new CopyOnWriteArrayList<>();
    private static final HttpServer API = apiStub();

    record Sent(String path, String authorization, JsonNode body) {

        String to() {
            return body.path("to").asString();
        }
    }

    @DynamicPropertySource
    static void api(DynamicPropertyRegistry registry) {
        registry.add("nivas.whatsapp.api-base", () -> "http://localhost:" + API.getAddress().getPort() + "/v21.0");
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private KafkaTemplate<String, String> kafka;

    @Autowired
    private EventCodec codec;

    @Autowired
    private RecipientContacts contacts;

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private WhatsAppProperties properties;

    @Autowired
    private com.nivas.notification.sms.SmsCaps smsCaps;

    @Autowired
    private WhatsAppCaps whatsAppCaps;

    private String phone;

    @BeforeEach
    void reset() {
        SENT.clear();
        phone = "+9197" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
    }

    @Test
    void aNewLeadReachesTheSellerOnWhatsAppOnlyWithTheirOptIn(CapturedOutput output) throws Exception {
        UUID optedIn = seller(phone);
        String otherPhone = "+9196" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        UUID notOptedIn = seller(otherPhone);
        mvc.perform(put("/api/v1/notifications/preferences")
                        .header("Authorization", TestTokens.bearer(TestTokens.user(optedIn, Role.OWNER)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"categories\":[{\"key\":\"LISTING_UPDATES\",\"whatsapp\":true}]}"))
                .andExpect(status().isOk());

        String sentKey = leadAlert(optedIn);
        String skippedKey = leadAlert(notOptedIn);

        await().atMost(Duration.ofSeconds(30)).until(() -> "SENT".equals(statusOf(sentKey))
                && "SKIPPED".equals(statusOf(skippedKey)));
        assertThat(SENT).noneMatch(sent -> sent.to().equals(otherPhone.substring(1)));
        Sent sent = sentTo(phone).getFirst();
        assertThat(sentTo(phone)).hasSize(1);
        assertThat(sent.path()).isEqualTo("/v21.0/109876543210/messages");
        assertThat(sent.authorization()).isEqualTo("Bearer " + TOKEN);
        assertThat(sent.body().path("messaging_product").asString()).isEqualTo("whatsapp");
        assertThat(sent.body().path("type").asString()).isEqualTo("template");
        JsonNode template = sent.body().path("template");
        assertThat(template.path("name").asString()).isEqualTo("nivas_new_enquiry");
        assertThat(template.path("language").path("code").asString()).isEqualTo("en_GB");
        List<String> values = new java.util.ArrayList<>();
        template.path("components").path(0).path("parameters").forEach(p -> values.add(p.path("text").asString()));
        assertThat(values).containsExactly("2 BHK in Baner", "Pune");
        // The buyer's details are for the app, never a WhatsApp parameter.
        assertThat(sent.body().toString()).doesNotContain("Meera", "9812300001", "parking");
        assertThat(delivery(sentKey).get("provider_message_id")).asString().startsWith("wamid.");
        assertThat(delivery(skippedKey).get("params")).isNull();

        assertThat(output.getAll()).doesNotContain(TOKEN).doesNotContain(APP_SECRET);
    }

    @Test
    void aCodeOnWhatsAppGoesOutAtOnceWithinItsOwnCaps(CapturedOutput output) throws Exception {
        sendCode("SIGN_IN", phone, "482913").andExpect(status().isAccepted());

        Sent sent = sentTo(phone).getFirst();
        JsonNode template = sent.body().path("template");
        assertThat(template.path("name").asString()).isEqualTo("nivas_sign_in_code");
        assertThat(template.path("components").path(0).path("parameters").path(0).path("text").asString())
                .isEqualTo("482913");
        assertThat(template.path("components").path(1).path("sub_type").asString()).isEqualTo("url");
        assertThat(template.path("components").path(1).path("parameters").path(0).path("text").asString())
                .isEqualTo("482913");

        // The same per-number limit as SMS, counted for WhatsApp on its own.
        for (int i = 1; i < properties.perDestinationHourly(); i++) {
            sendCode("SIGN_IN", phone, "10000" + i).andExpect(status().isAccepted());
        }
        sendCode("SIGN_IN", phone, "100009")
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("destination_limited"));
        assertThat(sentTo(phone)).hasSize(properties.perDestinationHourly());
        assertThat(redis.opsForValue().get("nivas:whatsapp:cap:platform")).isNotNull();

        // No approved template for this purpose: the channel is unavailable for it.
        sendCode("LEAD_CONTACT", phone, "200000")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("channel_unavailable"));

        assertThat(output.getAll()).doesNotContain(TOKEN).doesNotContain("482913");
    }

    /** The last fifth of the platform's WhatsApp cap is kept for sign-in codes, as for SMS. */
    @Test
    void theLastFifthOfThePlatformCapIsKeptForSignInCodes() throws Exception {
        String platform = "nivas:whatsapp:cap:platform";
        String before = redis.opsForValue().get(platform);
        try {
            redis.opsForValue().set(platform, Integer.toString((int) (properties.dailyCap() * 0.8)),
                    Duration.ofMinutes(5));
            sendCode("VERIFY_PHONE", phone, "300001")
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("sms_unavailable"));
            sendCode("SIGN_IN", phone, "300002").andExpect(status().isAccepted());
            assertThat(sentTo(phone)).hasSize(1);
        } finally {
            if (before == null) {
                redis.delete(platform);
            } else {
                redis.opsForValue().set(platform, before, Duration.ofDays(1));
            }
        }
    }

    /** Review B3-W3-3 (DEC-105): a busy seller's alerts never use up the number's allowance for codes. */
    @Test
    void alertsToANumberLeaveItsSignInCodesAlone() throws Exception {
        for (com.nivas.notification.caps.SendCaps caps : List.of(smsCaps, whatsAppCaps)) {
            for (int i = 0; i < properties.perDestinationHourly(); i++) {
                assertThat(caps.take(phone, "lead.new").outcome())
                        .isEqualTo(com.nivas.notification.caps.SendCaps.Outcome.ALLOWED);
            }
            assertThat(caps.take(phone, "lead.contact_revealed").outcome())
                    .isEqualTo(com.nivas.notification.caps.SendCaps.Outcome.DESTINATION_LIMITED);
            assertThat(caps.take(phone, "otp.sign_in").outcome())
                    .isEqualTo(com.nivas.notification.caps.SendCaps.Outcome.ALLOWED);
            caps.release(phone, "otp.sign_in");
        }
        sendCode("SIGN_IN", phone, "700001").andExpect(status().isAccepted());
        assertThat(sentTo(phone)).hasSize(1);
    }

    @Test
    void onlyASignedWebhookUpdatesADelivery() throws Exception {
        String dedupeKey = "otp:LOGIN:" + UUID.randomUUID();
        mvc.perform(post("/internal/notifications/otp").header("Authorization", SERVICE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("SIGN_IN", phone, "551199", dedupeKey)))
                .andExpect(status().isAccepted());
        String messageId = (String) delivery(dedupeKey).get("provider_message_id");
        byte[] update = """
                {"object":"whatsapp_business_account","entry":[{"id":"1","changes":[{"field":"messages",
                 "value":{"statuses":[{"id":"%s","status":"delivered","timestamp":"1700000000"}]}}]}]}
                """.formatted(messageId).getBytes(StandardCharsets.UTF_8);

        webhook(update, "sha256=" + "0".repeat(64)).andExpect(status().isUnauthorized());
        webhook(update, WhatsAppWebhookSignatureTest.sign("not-the-secret", update))
                .andExpect(status().isUnauthorized());
        webhook(update, null).andExpect(status().isUnauthorized());
        assertThat(delivery(dedupeKey).get("provider_status")).isEqualTo("accepted");

        // Review B3-W3-1: past 64 KB the body is refused before it is read whole, signed or not.
        byte[] huge = (new String(update, StandardCharsets.UTF_8).strip() + " ".repeat(properties.webhookMaxBytes()))
                .getBytes(StandardCharsets.UTF_8);
        webhook(huge, WhatsAppWebhookSignatureTest.sign(APP_SECRET, huge))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.code").value("payload_too_large"));
        assertThat(delivery(dedupeKey).get("provider_status")).isEqualTo("accepted");

        webhook(update, WhatsAppWebhookSignatureTest.sign(APP_SECRET, update)).andExpect(status().isOk());
        assertThat(delivery(dedupeKey).get("provider_status")).isEqualTo("delivered");
    }

    private UUID seller(String number) {
        UUID id = UUID.randomUUID();
        contacts.apply(new UserChanged(id, "seller." + id + "@example.test", "Ravi Kumar", number, true, Role.OWNER,
                true, true, null, null, null), 1);
        return id;
    }

    /** What lead-service sends a seller on the WhatsApp channel ({@code LeadEvents}). */
    private String leadAlert(UUID seller) {
        String dedupeKey = "lead:" + UUID.randomUUID() + ":owner:whatsapp";
        NotificationRequested request = new NotificationRequested(dedupeKey, "lead.new", seller, null, "WHATSAPP",
                Map.of("listingTitle", "2 BHK in Baner", "city", "Pune", "leadName", "Meera",
                        "leadPhone", "+919812300001", "message", "Is parking included?", "url", "/dashboard/leads"));
        kafka.send(Topics.NOTIFICATION, seller.toString(), codec.write(
                codec.envelope(EventTypes.NOTIFICATION_REQUESTED, seller.toString(), 0, request)));
        return dedupeKey;
    }

    private ResultActions sendCode(String purpose, String address, String code) throws Exception {
        return mvc.perform(post("/internal/notifications/otp").header("Authorization", SERVICE)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(purpose, address, code, "otp:" + purpose + ":" + UUID.randomUUID())));
    }

    /**
     * RC-BE-SECURITY-1 (DEC-115 a): through real Tomcat, MVC and Security, a percent-encoded webhook path is
     * bounded, checked and signed like the plain one. Before the fix the filter compared the raw URI, so an
     * encoded path skipped the 64 KB cap and MVC read the whole body.
     */
    @Test
    void anEncodedWebhookPathIsBoundedAndCheckedLikeThePlainOne() throws Exception {
        byte[] huge = ("{\"entry\":[]}" + " ".repeat(properties.webhookMaxBytes()))
                .getBytes(StandardCharsets.UTF_8);
        byte[] small = "{\"entry\":[]}".getBytes(StandardCharsets.UTF_8);
        for (String path : List.of("/api/v1/notifications/whatsapp/%77ebhook",
                "/api/v1/notifications/%77hats%61pp/web%68%6Fok", "/api/v1/notifications/whatsapp/%57EBHOOK")) {
            java.net.http.HttpResponse<String> tooBig = postRaw(path, huge,
                    WhatsAppWebhookSignatureTest.sign(APP_SECRET, huge));
            assertThat(tooBig.statusCode()).as(path).isEqualTo(413);
            assertThat(tooBig.body()).as(path).contains("payload_too_large");
        }
        for (String path : List.of("/api/v1/notifications/whatsapp/%77ebhook",
                "/api/v1/notifications/%77hats%61pp/web%68%6Fok")) {
            // Within the cap the encoded path is the webhook: signed is accepted, unsigned is not.
            assertThat(postRaw(path, small, WhatsAppWebhookSignatureTest.sign(APP_SECRET, small)).statusCode())
                    .as(path).isEqualTo(200);
            assertThat(postRaw(path, small, "sha256=" + "0".repeat(64)).statusCode()).as(path).isEqualTo(401);
        }
    }

    private java.net.http.HttpResponse<String> postRaw(String rawPath, byte[] body, String signature)
            throws Exception {
        java.net.http.HttpRequest request = java.net.http.HttpRequest
                .newBuilder(java.net.URI.create("http://127.0.0.1:" + port + rawPath))
                .header("Content-Type", "application/json").header("X-Hub-Signature-256", signature)
                .POST(java.net.http.HttpRequest.BodyPublishers.ofByteArray(body)).build();
        try (java.net.http.HttpClient client = java.net.http.HttpClient.newBuilder()
                .proxy(java.net.ProxySelector.of(null)).build()) {
            return client.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
        }
    }

    private ResultActions webhook(byte[] body, String signature) throws Exception {
        var request = post(WhatsAppWebhookController.PATH).contentType(MediaType.APPLICATION_JSON).content(body);
        if (signature != null) {
            request = request.header("X-Hub-Signature-256", signature);
        }
        return mvc.perform(request);
    }

    private static String body(String purpose, String address, String code, String dedupeKey) {
        return """
                {"purpose":"%s","channel":"WHATSAPP","address":"%s","code":"%s","dedupeKey":"%s","expiresInMinutes":10}
                """.formatted(purpose, address, code, dedupeKey);
    }

    private Map<String, Object> delivery(String dedupeKey) {
        return jdbc.sql("""
                SELECT status, channel, params::text AS params, provider_message_id, provider_status
                  FROM notification_deliveries WHERE dedupe_key = :key
                """).param("key", dedupeKey).query().singleRow();
    }

    private String statusOf(String dedupeKey) {
        return jdbc.sql("SELECT status FROM notification_deliveries WHERE dedupe_key = :key")
                .param("key", dedupeKey).query(String.class).optional().orElse(null);
    }

    /** What the stub was asked to send to this number (messages from other tests may land late). */
    private static List<Sent> sentTo(String e164) {
        return SENT.stream().filter(sent -> sent.to().equals(e164.substring(1))).toList();
    }

    private static HttpServer apiStub() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/v21.0/", WhatsAppIT::handle);
            server.start();
            return server;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private static void handle(HttpExchange exchange) throws IOException {
        byte[] raw;
        try (InputStream in = exchange.getRequestBody()) {
            raw = in.readAllBytes();
        }
        SENT.add(new Sent(exchange.getRequestURI().getPath(), exchange.getRequestHeaders().getFirst("Authorization"),
                JSON.readTree(raw)));
        byte[] body = ("{\"messaging_product\":\"whatsapp\",\"messages\":[{\"id\":\"wamid."
                + UUID.randomUUID().toString().replace("-", "") + "\"}]}").getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TopicsConfig {
        @Bean
        NewTopic notificationTopic() {
            return TopicBuilder.name(Topics.NOTIFICATION).partitions(1).build();
        }
    }
}
