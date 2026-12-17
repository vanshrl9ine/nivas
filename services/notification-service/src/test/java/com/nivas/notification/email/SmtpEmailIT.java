package com.nivas.notification.email;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetup;
import com.nivas.contracts.identity.Role;
import com.nivas.notification.NotificationChannel;
import com.nivas.notification.delivery.DeliveryDispatcher;
import com.nivas.notification.delivery.DeliveryLog;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.mail.Multipart;
import jakarta.mail.internet.MimeMessage;

/**
 * BE3-08 against a real SMTP server (GreenMail): what arrives, its headers,
 * links and footer; a server that is down; and what never reaches the log.
 */
@RequiresDocker
@SpringBootTest(properties = {
        "nivas.email.provider=smtp",
        "nivas.email.from=hello@nivas.test",
        "nivas.email.reply-to=support@nivas.test",
        "nivas.email.site-url=https://www.nivas.test",
        "nivas.email.postal-address=Nivas Homes Pvt Ltd, 12 MG Road, Bengaluru 560001",
        "nivas.email.api-base-url=https://api.nivas.test",
        "spring.mail.host=localhost",
        "spring.mail.username=" + SmtpEmailIT.SMTP_USER,
        "spring.mail.password=" + SmtpEmailIT.SMTP_PASSWORD,
        "spring.mail.properties.mail.smtp.starttls.enable=false",
        "spring.mail.properties.mail.smtp.starttls.required=false",
        "spring.mail.properties.mail.smtp.connectiontimeout=1000",
        "nivas.notification.max-attempts=3",
        // The test drives every attempt itself.
        "nivas.notification.retry-interval=PT1H",
        // No broker in this test: nothing here arrives by Kafka, and the outbox
        // rows it records are checked in the table, not published.
        "spring.kafka.listener.auto-startup=false",
        "nivas.outbox.relay-enabled=false" })
@AutoConfigureMockMvc
@ActiveProfiles("test")
@ExtendWith(OutputCaptureExtension.class)
@Import({ Containers.Postgres.class, Containers.Redis.class })
class SmtpEmailIT {

    static final String SMTP_USER = "nivas-smtp";
    static final String SMTP_PASSWORD = "smtp-pass-5f4e3d2c1b";
    private static final String SITE = "https://www.nivas.test";

    private static final int PORT = freePort();
    private static GreenMail smtp = start();

    @DynamicPropertySource
    static void smtpPort(DynamicPropertyRegistry registry) {
        registry.add("spring.mail.port", () -> PORT);
    }

    @AfterAll
    static void stop() {
        smtp.stop();
    }

    @Autowired
    private DeliveryLog deliveries;

    @Autowired
    private DeliveryDispatcher dispatcher;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private MeterRegistry meters;

    @Autowired
    private MockMvc mvc;

    @BeforeEach
    void emptyMailboxes() throws Exception {
        if (!smtp.isRunning()) {
            smtp = start();
        }
        smtp.purgeEmailFromAllMailboxes();
    }

    @Test
    void theFourKindsOfMailArriveMultipartWithHeadersLinksAndFooter(CapturedOutput output) throws Exception {
        UUID reset = send("auth.password_reset_email", "asha@example.test",
                Map.of("url", "/reset-password?token=tok-123", "expiresInMinutes", "30"));
        UUID lead = send("lead.new", "owner@example.test", Map.of("listingTitle", "2 BHK in Baner", "city", "Pune",
                "ref", "NV7K2Q9X", "url", "/dashboard/leads"));
        UUID receipt = send("billing.receipt", "payer@example.test", Map.of("packageName", "Gold", "currency", "INR",
                "amount", "999.00", "orderId", "ord_42", "invoiceNumber", "NIV/2026-27/000042",
                "url", "/dashboard/orders"));
        UUID alert = send("saved_search.alert", "seeker@example.test", Map.of("matchCount", "2",
                "savedSearchName", "2 BHK Baner", "url", "/search?city=pune", "unsubscribeToken", "v1.alert.sig",
                "ref", "NV7K2Q9X", "listingTitle", "2 BHK in Baner"));

        assertThat(smtp.waitForIncomingEmail(10_000, 4)).isTrue();
        Map<String, MimeMessage> byTo = new HashMap<>();
        for (MimeMessage message : smtp.getReceivedMessages()) {
            byTo.put(message.getAllRecipients()[0].toString(), message);
        }

        for (var entry : Map.of("asha@example.test", reset, "owner@example.test", lead, "payer@example.test", receipt,
                "seeker@example.test", alert).entrySet()) {
            MimeMessage message = byTo.get(entry.getKey());
            assertThat(message).as(entry.getKey()).isNotNull();
            assertThat(message.getHeader("From")[0]).isEqualTo("Nivas <hello@nivas.test>");
            assertThat(message.getHeader("Reply-To")[0]).isEqualTo("support@nivas.test");
            assertThat(message.getMessageID()).isEqualTo("<" + entry.getValue() + "@nivas.test>");
            Parts parts = parts(message);
            for (String part : new String[] { parts.text, parts.html }) {
                assertThat(part).contains("12 MG Road, Bengaluru 560001").contains(SITE + "/grievance?")
                        .contains(SITE + "/safety?");
            }
            assertThat(parts.html).doesNotContain("href=\"/").doesNotContain("href=\"http://");
            assertThat(statusOf(entry.getValue())).isEqualTo("SENT");
            boolean isAlert = entry.getKey().equals("seeker@example.test");
            assertThat(message.getHeader("List-Unsubscribe") != null).as(entry.getKey()).isEqualTo(isAlert);
            assertThat(message.getHeader("List-Unsubscribe-Post") != null).as(entry.getKey()).isEqualTo(isAlert);
        }

        assertThat(parts(byTo.get("asha@example.test")).text)
                .contains(SITE + "/reset-password?token=tok-123&utm_source=nivas&utm_medium=email");
        assertThat(parts(byTo.get("owner@example.test")).html)
                .contains(SITE + "/properties/NV7K2Q9X?utm_source=nivas&amp;utm_medium=email&amp;utm_campaign=lead_new");
        // PM-SELLER-06: rupees in Indian format and the invoice number, not the order id.
        for (String part : new String[] { parts(byTo.get("payer@example.test")).text,
                parts(byTo.get("payer@example.test")).html }) {
            assertThat(part).contains("₹999").contains("NIV/2026-27/000042").doesNotContain("INR 999.00")
                    .doesNotContain("ord_42");
        }
        assertThat(byTo.get("seeker@example.test").getHeader("List-Unsubscribe")[0]).isEqualTo(
                "<https://api.nivas.test/api/v1/saved-searches/unsubscribe/one-click?t=v1.alert.sig>, "
                        + "<mailto:unsubscribe@nivas.test?subject=unsubscribe>");
        assertThat(byTo.get("seeker@example.test").getHeader("List-Unsubscribe-Post")[0])
                .isEqualTo("List-Unsubscribe=One-Click");

        // The reset token and the body stay out of the log; the address is masked; the password never shows.
        assertThat(ours(output)).contains("[EMAIL] delivery=" + reset).doesNotContain("tok-123")
                .doesNotContain("asha@example.test").doesNotContain(SMTP_PASSWORD);
        // The reset link's secret does not outlive the delivery.
        assertThat(jdbc.sql("SELECT params IS NULL FROM notification_deliveries WHERE id = :id").param("id", reset)
                .query(Boolean.class).single()).isTrue();
    }

    @Test
    void anUnreachableServerIsRetriedThenDeadLettered(CapturedOutput output) throws Exception {
        smtp.stop();
        double before = meters.counter("notifications_dead_lettered_total", "channel", "email").count();
        UUID id = send("lead.new", "owner2@example.test", Map.of("listingTitle", "Villa", "city", "Goa", "ref", "NVAAAA22"));

        assertThat(statusOf(id)).isEqualTo("FAILED");
        Map<String, Object> first = jdbc.sql("""
                SELECT attempts, extract(epoch FROM next_attempt_at - now()) AS wait FROM notification_deliveries
                 WHERE id = :id""").param("id", id).query().singleRow();
        assertThat(((Number) first.get("attempts")).intValue()).isEqualTo(1);
        // Email waits a minute before its first retry.
        assertThat(((Number) first.get("wait")).doubleValue()).isBetween(50.0, 61.0);

        for (int attempt = 2; attempt <= 3; attempt++) {
            jdbc.sql("UPDATE notification_deliveries SET next_attempt_at = now() WHERE id = :id").param("id", id)
                    .update();
            dispatcher.attempt(id);
        }
        assertThat(statusOf(id)).isEqualTo("DEAD");
        assertThat(meters.counter("notifications_dead_lettered_total", "channel", "email").count())
                .isEqualTo(before + 1);
        // DEAD is final: nothing picks it up again.
        jdbc.sql("UPDATE notification_deliveries SET next_attempt_at = now() WHERE id = :id").param("id", id).update();
        dispatcher.attempt(id);
        assertThat(jdbc.sql("SELECT attempts FROM notification_deliveries WHERE id = :id").param("id", id)
                .query(Integer.class).single()).isEqualTo(3);
        assertThat(ours(output)).doesNotContain(SMTP_PASSWORD).doesNotContain("owner2@example.test");
    }

    @Test
    void aSponsoredAlertCountsOneEmailImpressionOnlyWhenTheSendSucceeds() throws Exception {
        UUID placement = UUID.randomUUID();
        UUID listing = UUID.randomUUID();
        Map<String, String> params = sponsoredAlert(placement, listing);

        UUID sent = send("saved_search.alert", "seeker2@example.test", params);
        assertThat(smtp.waitForIncomingEmail(10_000, 1)).isTrue();
        assertThat(statusOf(sent)).isEqualTo("SENT");
        Parts parts = parts(smtp.getReceivedMessages()[0]);
        assertThat(parts.html).contains("Promoted", "P1 2 BHK in Koramangala", "href=\"" + SITE + "/r/v1.p1email.sig\"");
        assertThat(parts.html.indexOf("Promoted")).isGreaterThan(parts.html.indexOf("Matched 2 BHK"));
        assertThat(impressions(sent)).singleElement().satisfies(event -> {
            assertThat(event.get("placementId")).isEqualTo(placement.toString());
            assertThat(event.get("listingId")).isEqualTo(listing.toString());
            assertThat(event.get("surface")).isEqualTo("ALERT_EMAIL");
            assertThat(event.get("type")).isEqualTo("IMPRESSION");
            assertThat(event.get("channel")).isEqualTo("EMAIL");
            assertThat(event.get("scopeKey")).isEqualTo("");
            assertThat(event.get("aggregateId")).isEqualTo(placement.toString());
        });
        // A second attempt at a SENT delivery does nothing, so it counts nothing more.
        dispatcher.attempt(sent);
        assertThat(impressions(sent)).hasSize(1);

        smtp.stop();
        UUID failed = send("saved_search.alert", "seeker3@example.test", sponsoredAlert(placement, listing));
        assertThat(statusOf(failed)).isEqualTo("FAILED");
        assertThat(impressions(failed)).isEmpty();
        // An unsponsored alert counts nothing either.
        smtp = start();
        UUID plain = send("saved_search.alert", "seeker4@example.test", Map.of("matchCount", "1",
                "savedSearchName", "Plain", "homes.0.ref", "NVPLAIN01", "homes.0.title", "Plain home",
                "unsubscribeToken", "v1.alert.sig"));
        assertThat(statusOf(plain)).isEqualTo("SENT");
        assertThat(impressions(plain)).isEmpty();
    }

    @Test
    void theAlertsInAppItemCarriesTheSponsorWithItsInAppToken() throws Exception {
        UUID seeker = UUID.randomUUID();
        UUID placement = UUID.randomUUID();
        UUID listing = UUID.randomUUID();
        UUID sponsored = deliveries.enqueue("it:" + UUID.randomUUID(), "saved_search.alert", NotificationChannel.IN_APP,
                seeker, null, sponsoredAlert(placement, listing), null).orElseThrow();
        dispatcher.attempt(sponsored);
        UUID other = deliveries.enqueue("it:" + UUID.randomUUID(), "lead.new", NotificationChannel.IN_APP, seeker,
                null, Map.of("listingTitle", "Villa", "city", "Goa", "url", "/dashboard/leads"), null).orElseThrow();
        dispatcher.attempt(other);
        assertThat(impressions(sponsored)).as("in-app impressions come from the web").isEmpty();

        mvc.perform(get("/api/v1/notifications").header("Authorization",
                        TestTokens.bearer(TestTokens.user(seeker, Role.SEEKER))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(2))
                .andExpect(jsonPath("$.content[?(@.template == 'saved_search.alert')].promotion.surface")
                        .value("ALERT_EMAIL"))
                .andExpect(jsonPath("$.content[?(@.template == 'saved_search.alert')].promotion.creativeSlot")
                        .value("alert_inapp_1"))
                .andExpect(jsonPath("$.content[?(@.template == 'saved_search.alert')].promotion.impressionToken")
                        .value("v1.p1inapp.sig"))
                .andExpect(jsonPath("$.content[?(@.template == 'saved_search.alert')].promotion.listing.id")
                        .value(listing.toString()))
                .andExpect(jsonPath("$.content[?(@.template == 'saved_search.alert')].promotion.listing.ref")
                        .value("NVP1AAAAA"))
                .andExpect(jsonPath("$.content[?(@.template == 'saved_search.alert')].promotion.listing.price")
                        .value(44000))
                .andExpect(jsonPath("$.content[?(@.template == 'saved_search.alert')].promotion.listing.bedrooms")
                        .value(2))
                .andExpect(jsonPath("$.content[?(@.template == 'lead.new')].promotion").isEmpty())
                .andExpect(jsonPath("$.content[*].promotion.emailToken").isEmpty());
    }

    @Test
    void readinessSaysEmailIsOnAndTheEnvironmentIsNotExposed() throws Exception {
        mvc.perform(get("/actuator/health/readiness"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.components.email.details.email").value("enabled"));
        String admin = TestTokens.bearer(TestTokens.user(UUID.randomUUID(), Role.ADMIN));
        mvc.perform(get("/actuator/env").header("Authorization", admin)).andExpect(status().isNotFound());
        String health = mvc.perform(get("/actuator/health/readiness")).andReturn().getResponse().getContentAsString();
        assertThat(health).doesNotContain(SMTP_PASSWORD).doesNotContain("localhost");
    }

    /** The log lines of the service itself; the test SMTP server logs its own mailbox names. */
    private static String ours(CapturedOutput output) {
        return output.getAll().lines().filter(line -> !line.contains("c.icegreen.")).reduce("", (a, b) -> a + b + "\n");
    }

    private UUID send(String template, String address, Map<String, String> params) {
        UUID id = deliveries.enqueue("it:" + UUID.randomUUID(), template, NotificationChannel.EMAIL, null, address,
                params, null).orElseThrow();
        dispatcher.attempt(id);
        return id;
    }

    private static Map<String, String> sponsoredAlert(UUID placement, UUID listing) {
        Map<String, String> params = new HashMap<>(Map.of("matchCount", "1", "savedSearchName", "2 BHK rent Bengaluru",
                "url", "/saved-searches", "unsubscribeToken", "v1.alert.sig", "homes.0.ref", "NVMATCH01",
                "homes.0.title", "Matched 2 BHK", "homes.0.price", "₹42,000/month"));
        params.putAll(Map.of("promotion.surface", "ALERT_EMAIL", "promotion.placementId", placement.toString(),
                "promotion.listingId", listing.toString(), "promotion.creativeSlot", "alert_email_1",
                "promotion.emailToken", "v1.p1email.sig", "promotion.inAppToken", "v1.p1inapp.sig",
                "promotion.ref", "NVP1AAAAA", "promotion.title", "P1 2 BHK in Koramangala",
                "promotion.price", "44000", "promotion.priceText", "₹44,000/month"));
        params.putAll(Map.of("promotion.bedrooms", "2", "promotion.localityName", "Koramangala",
                "promotion.city", "Bengaluru"));
        return params;
    }

    /** The PromotionEvents recorded for one delivery, with the envelope's aggregate id. */
    private List<Map<String, String>> impressions(UUID deliveryId) {
        return jdbc.sql("""
                SELECT payload -> 'payload' ->> 'placementId' AS "placementId",
                       payload -> 'payload' ->> 'listingId'   AS "listingId",
                       payload -> 'payload' ->> 'surface'     AS "surface",
                       payload -> 'payload' ->> 'type'        AS "type",
                       payload -> 'payload' ->> 'channel'     AS "channel",
                       payload -> 'payload' ->> 'scopeKey'    AS "scopeKey",
                       aggregate_id                           AS "aggregateId"
                FROM outbox_events
                WHERE topic = 'nivas.promotion.v1' AND payload -> 'payload' ->> 'dedupeKey' = :id""")
                .param("id", deliveryId.toString())
                .query((rs, n) -> {
                    Map<String, String> row = new HashMap<>();
                    for (String column : List.of("placementId", "listingId", "surface", "type", "channel",
                            "scopeKey", "aggregateId")) {
                        row.put(column, rs.getString(column));
                    }
                    return row;
                })
                .list();
    }

    private String statusOf(UUID id) {
        return jdbc.sql("SELECT status FROM notification_deliveries WHERE id = :id").param("id", id)
                .query(String.class).single();
    }

    private record Parts(String text, String html) {
    }

    private static Parts parts(MimeMessage message) throws Exception {
        assertThat(message.getContentType()).startsWith("multipart/");
        String text = null;
        String html = null;
        java.util.Deque<Object> todo = new java.util.ArrayDeque<>();
        todo.add(message.getContent());
        while (!todo.isEmpty()) {
            Object content = todo.poll();
            if (content instanceof Multipart multipart) {
                for (int i = 0; i < multipart.getCount(); i++) {
                    var part = multipart.getBodyPart(i);
                    if (part.isMimeType("text/plain")) {
                        text = GreenMailUtil.getBody(part);
                    } else if (part.isMimeType("text/html")) {
                        html = GreenMailUtil.getBody(part);
                    } else {
                        todo.add(part.getContent());
                    }
                }
            }
        }
        assertThat(text).isNotNull();
        assertThat(html).isNotNull();
        return new Parts(decode(text), decode(html));
    }

    /** Bodies come quoted-printable; undo the soft line breaks and escapes for plain assertions. */
    private static String decode(String body) throws Exception {
        if (!body.contains("=\r\n") && !body.contains("=3D")) {
            return body;
        }
        try (var in = jakarta.mail.internet.MimeUtility.decode(
                new java.io.ByteArrayInputStream(body.getBytes(java.nio.charset.StandardCharsets.US_ASCII)),
                "quoted-printable")) {
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    private static GreenMail start() {
        GreenMail server = new GreenMail(new ServerSetup(PORT, "127.0.0.1", ServerSetup.PROTOCOL_SMTP));
        server.setUser("ignored@nivas.test", SMTP_USER, SMTP_PASSWORD);
        server.start();
        return server;
    }

    private static int freePort() {
        try (var socket = new java.net.ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (java.io.IOException ex) {
            throw new java.io.UncheckedIOException(ex);
        }
    }
}
