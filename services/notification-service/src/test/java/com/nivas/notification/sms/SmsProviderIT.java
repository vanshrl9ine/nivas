package com.nivas.notification.sms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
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
import com.nivas.contracts.identity.Role;
import com.nivas.messaging.EventCodec;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * BE3-07 against a stub of the SMS vendor: what goes over the wire for a code,
 * the DLT rules, the one retry, the caps, the signed status callback, and what
 * the logs never show.
 */
@RequiresDocker
@SpringBootTest(properties = {
        "nivas.sms.provider=exotel",
        "nivas.sms.account-sid=AC-it-account",
        "nivas.sms.api-key=it-api-key-0f9e8d",
        "nivas.sms.api-token=it-api-token-7c6b5a",
        "nivas.sms.sender-id=NIVASS",
        "nivas.sms.dlt-entity-id=1101000000000099",
        "nivas.sms.dlt-template-ids=otp.sign_in=1107000000000001,otp.verify_phone=1107000000000002,"
                + "lead.new=1107000000000005",
        "nivas.sms.callback-base-url=https://api.nivas.test",
        "nivas.sms.retry-backoff=100ms" })
@AutoConfigureMockMvc
@ActiveProfiles("test")
@ExtendWith(OutputCaptureExtension.class)
@Import({ Containers.Postgres.class, Containers.Redis.class, Containers.Kafka.class, SmsProviderIT.TopicsConfig.class })
class SmsProviderIT {

    private static final String API_KEY = "it-api-key-0f9e8d";
    private static final String API_TOKEN = "it-api-token-7c6b5a";
    private static final String SEND_PATH = "/v1/Accounts/AC-it-account/Sms/send.json";
    private static final String SERVICE = TestTokens.bearer(TestTokens.service("otp-service"));

    /** What the vendor stub was asked, oldest first. */
    private static final List<Sent> SENT = new CopyOnWriteArrayList<>();
    /** Statuses the stub answers with, one per request; empty means 200. */
    private static final Queue<Integer> ANSWERS = new ConcurrentLinkedQueue<>();
    private static final HttpServer VENDOR = vendorStub();

    record Sent(String authorization, Map<String, String> form) {
    }

    @DynamicPropertySource
    static void vendor(DynamicPropertyRegistry registry) {
        registry.add("nivas.sms.base-url", () -> "http://localhost:" + VENDOR.getAddress().getPort());
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private MeterRegistry meters;

    @Autowired
    private KafkaTemplate<String, String> kafka;

    @Autowired
    private EventCodec codec;

    @Autowired
    private org.springframework.data.redis.core.StringRedisTemplate redis;

    @Autowired
    private SmsProperties smsProperties;

    private String phone;

    @BeforeEach
    void reset() {
        SENT.clear();
        ANSWERS.clear();
        phone = "+9198" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
    }

    @Test
    void aSignInCodeGoesOutOnceAsTheRegisteredDltTemplate(CapturedOutput output) throws Exception {
        String dedupeKey = "otp:LOGIN:" + UUID.randomUUID();

        sendCode("SIGN_IN", phone, "482913", dedupeKey).andExpect(status().isAccepted());

        assertThat(sent()).hasSize(1);
        Sent sent = sent().getFirst();
        assertThat(sent.authorization()).isEqualTo("Basic " + Base64.getEncoder()
                .encodeToString((API_KEY + ":" + API_TOKEN).getBytes(StandardCharsets.UTF_8)));
        assertThat(sent.form())
                .containsEntry("From", "NIVASS")
                .containsEntry("To", phone)
                .containsEntry("DltEntityId", "1101000000000099")
                .containsEntry("DltTemplateId", "1107000000000001")
                .containsEntry("Body", "482913 is your Nivas sign-in code. It expires in 10 minutes. "
                        + "Do not share it with anyone. - Nivas");
        assertThat(sent.form().get("StatusCallback"))
                .startsWith("https://api.nivas.test" + SmsStatusController.PATH + "?t=v1.");

        Map<String, Object> row = delivery(dedupeKey);
        assertThat(row).containsEntry("status", "SENT").containsEntry("template", "otp.sign_in")
                .containsEntry("channel", "SMS").containsEntry("provider_status", "queued");
        assertThat(row.get("params")).isNull();
        assertThat((String) row.get("provider_message_id")).startsWith("SM");

        // otp-service retrying the same call: handled the first time, not sent again.
        sendCode("SIGN_IN", phone, "482913", dedupeKey).andExpect(status().isAccepted());
        assertThat(sent()).hasSize(1);

        // Neither the credentials, the full number nor the code reach the log.
        assertThat(output).doesNotContain(API_KEY).doesNotContain(API_TOKEN)
                .doesNotContain(phone.substring(3)).doesNotContain("482913");
    }

    @Test
    void theStatusCallbackCountsOnlyWithItsSignedToken() throws Exception {
        String dedupeKey = "otp:VERIFY_PHONE:" + UUID.randomUUID();
        sendCode("VERIFY_PHONE", phone, "771204", dedupeKey).andExpect(status().isAccepted());
        assertThat(sent().getFirst().form()).containsEntry("DltTemplateId", "1107000000000002");
        String callback = sent().getFirst().form().get("StatusCallback");
        String token = callback.substring(callback.indexOf("?t=") + 3);

        // A forged or tampered token: the same 204, and nothing changes.
        callback("v1.forged.token", "delivered").andExpect(status().isNoContent());
        callback(token.substring(0, token.length() - 2) + "xx", "delivered").andExpect(status().isNoContent());
        callback(null, "delivered").andExpect(status().isNoContent());
        assertThat(delivery(dedupeKey)).containsEntry("provider_status", "queued");

        callback(token, "delivered").andExpect(status().isNoContent());
        assertThat(delivery(dedupeKey)).containsEntry("provider_status", "delivered");
        assertThat(delivery(dedupeKey).get("provider_status_at")).isNotNull();

        // The vendor's word is stored, but only as a short plain token.
        callback(token, "<b>failed</b> because of reasons that go on and on and on").andExpect(status().isNoContent());
        assertThat((String) delivery(dedupeKey).get("provider_status")).matches("[A-Za-z0-9_-]{1,32}");
    }

    @Test
    void aTemplateWithoutADltIdIsNeverSent() throws Exception {
        double before = unregistered("otp.lead_contact");
        String dedupeKey = "otp:LEAD_CONTACT:" + UUID.randomUUID();

        sendCode("LEAD_CONTACT", phone, "120934", dedupeKey)
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("sms_unavailable"));

        assertThat(sent()).isEmpty();
        assertThat(unregistered("otp.lead_contact")).isEqualTo(before + 1);
        assertThat(delivery(dedupeKey)).containsEntry("status", "FAILED");
        assertThat(delivery(dedupeKey).get("params")).isNull();
    }

    @Test
    void aProviderFailureIsRetriedOnceThenReportedAsSmsUnavailable() throws Exception {
        ANSWERS.add(500);
        ANSWERS.add(503);
        sendCode("SIGN_IN", phone, "300100", "otp:LOGIN:" + UUID.randomUUID())
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("sms_unavailable"));
        assertThat(sent()).hasSize(2);

        // One failure then success: the retry delivers it.
        SENT.clear();
        ANSWERS.add(502);
        sendCode("SIGN_IN", phone, "300101", "otp:LOGIN:" + UUID.randomUUID()).andExpect(status().isAccepted());
        assertThat(sent()).hasSize(2);

        // A 4xx is our request or our account: retrying cannot help.
        SENT.clear();
        ANSWERS.add(400);
        sendCode("SIGN_IN", phone, "300102", "otp:LOGIN:" + UUID.randomUUID())
                .andExpect(status().isServiceUnavailable());
        assertThat(sent()).hasSize(1);
    }

    @Test
    void theSixthCodeToOneNumberInAnHourIsDestinationLimited() throws Exception {
        for (int i = 0; i < 5; i++) {
            sendCode("SIGN_IN", phone, "10000" + i, "otp:LOGIN:" + UUID.randomUUID()).andExpect(status().isAccepted());
        }
        String retryAfter = sendCode("SIGN_IN", phone, "100009", "otp:LOGIN:" + UUID.randomUUID())
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("destination_limited"))
                .andExpect(header().exists("Retry-After"))
                .andReturn().getResponse().getHeader("Retry-After");
        assertThat(Long.parseLong(retryAfter)).isBetween(1L, 3600L);
        assertThat(sent()).hasSize(5);

        // Other numbers are not affected.
        String other = "+9197" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        sendCode("SIGN_IN", other, "100010", "otp:LOGIN:" + UUID.randomUUID()).andExpect(status().isAccepted());
    }

    /** Review B3-W1-9: past 80% of the platform cap only sign-in codes still go out. */
    @Test
    void theLastFifthOfThePlatformCapIsKeptForSignInCodes() throws Exception {
        String platform = "nivas:sms:cap:platform";
        String before = redis.opsForValue().get(platform);
        try {
            redis.opsForValue().set(platform, Integer.toString((int) (smsProperties.dailyCap() * 0.8)),
                    java.time.Duration.ofMinutes(5));
            sendCode("VERIFY_PHONE", phone, "200001", "otp:VERIFY_PHONE:" + UUID.randomUUID())
                    .andExpect(status().isServiceUnavailable());
            sendCode("SIGN_IN", phone, "200002", "otp:LOGIN:" + UUID.randomUUID())
                    .andExpect(status().isAccepted());
            assertThat(sent()).hasSize(1);
        } finally {
            if (before == null) {
                redis.delete(platform);
            } else {
                redis.opsForValue().set(platform, before, java.time.Duration.ofDays(1));
            }
        }
    }

    @Test
    void codesThatCannotBeSentAreRefusedWithAReason() throws Exception {
        sendCode("SIGN_IN", "+14155550100", "123456", "otp:LOGIN:" + UUID.randomUUID())
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("sms_unavailable"));
        mvc.perform(post("/internal/notifications/otp").header("Authorization", SERVICE)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("SIGN_IN", "WHATSAPP", phone, "123456", "otp:LOGIN:" + UUID.randomUUID())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("channel_unavailable"));
        mvc.perform(post("/internal/notifications/otp").header("Authorization", SERVICE)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("SIGN_IN", "SMS", phone, "not-a-code", "otp:LOGIN:" + UUID.randomUUID())))
                .andExpect(status().isBadRequest());
        assertThat(sent()).isEmpty();
        assertThat(SENT).noneMatch(sent -> "+14155550100".equals(sent.form().get("To")));
    }

    @Test
    void onlyServicesMayAskForACode() throws Exception {
        String json = body("SIGN_IN", "SMS", phone, "123456", "otp:LOGIN:" + UUID.randomUUID());
        mvc.perform(post("/internal/notifications/otp").contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/internal/notifications/otp")
                .header("Authorization", TestTokens.bearer(TestTokens.user(UUID.randomUUID(), Role.ADMIN)))
                .contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isForbidden());
        assertThat(sent()).isEmpty();
    }

    @Test
    void aQueuedTransactionalSmsGoesOutAsItsDltTemplate() {
        String dedupeKey = "lead:" + UUID.randomUUID() + ":owner";
        UUID seller = UUID.randomUUID();
        NotificationRequested request = new NotificationRequested(dedupeKey, "lead.new", seller, phone, "SMS",
                Map.of("listingTitle", "2 BHK in Baner", "city", "Pune", "url", "/seller/leads"));
        kafka.send(Topics.NOTIFICATION, seller.toString(), codec.write(
                codec.envelope(EventTypes.NOTIFICATION_REQUESTED, seller.toString(), 0, request)));

        await().atMost(Duration.ofSeconds(30)).until(() -> "SENT".equals(statusOf(dedupeKey)));
        assertThat(sent()).singleElement().satisfies(sent -> assertThat(sent.form())
                .containsEntry("DltTemplateId", "1107000000000005")
                .containsEntry("To", phone)
                .containsEntry("Body", "New enquiry on Nivas for 2 BHK in Baner in Pune. "
                        + "Open your leads on Nivas to respond. - Nivas"));
        assertThat((String) delivery(dedupeKey).get("provider_message_id")).startsWith("SM");
    }

    private ResultActions sendCode(String purpose, String address, String code, String dedupeKey) throws Exception {
        return mvc.perform(post("/internal/notifications/otp").header("Authorization", SERVICE)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(purpose, "SMS", address, code, dedupeKey)));
    }

    private ResultActions callback(String token, String vendorStatus) throws Exception {
        var request = post(SmsStatusController.PATH).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("SmsSid", "SM-anything").param("Status", vendorStatus);
        if (token != null) {
            request = request.queryParam("t", token);
        }
        return mvc.perform(request);
    }

    private static String body(String purpose, String channel, String address, String code, String dedupeKey) {
        return """
                {"purpose":"%s","channel":"%s","address":"%s","code":"%s","dedupeKey":"%s","expiresInMinutes":10}
                """.formatted(purpose, channel, address, code, dedupeKey);
    }

    private Map<String, Object> delivery(String dedupeKey) {
        return jdbc.sql("""
                SELECT status, template, channel, params::text AS params, provider_message_id, provider_status,
                       provider_status_at
                  FROM notification_deliveries WHERE dedupe_key = :key
                """).param("key", dedupeKey).query().singleRow();
    }

    /** What the stub was asked to send to this test's number (deliveries from other tests may land late). */
    private List<Sent> sent() {
        return SENT.stream().filter(sent -> phone.equals(sent.form().get("To"))).toList();
    }

    private String statusOf(String dedupeKey) {
        return jdbc.sql("SELECT status FROM notification_deliveries WHERE dedupe_key = :key")
                .param("key", dedupeKey).query(String.class).optional().orElse(null);
    }

    private double unregistered(String template) {
        return meters.counter("sms_template_unregistered_total", "template", template).count();
    }

    private static HttpServer vendorStub() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext(SEND_PATH, SmsProviderIT::handleSend);
            server.start();
            return server;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private static void handleSend(HttpExchange exchange) throws IOException {
        String raw;
        try (InputStream in = exchange.getRequestBody()) {
            raw = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        Map<String, String> form = new LinkedHashMap<>();
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                form.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        SENT.add(new Sent(exchange.getRequestHeaders().getFirst("Authorization"), form));
        Integer answer = ANSWERS.poll();
        int status = answer == null ? 200 : answer;
        byte[] body = (status == 200
                ? "{\"SMSMessage\":{\"Sid\":\"SM" + UUID.randomUUID().toString().replace("-", "")
                        + "\",\"Status\":\"queued\"}}"
                : "{\"RestException\":{\"Status\":" + status + "}}").getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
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
