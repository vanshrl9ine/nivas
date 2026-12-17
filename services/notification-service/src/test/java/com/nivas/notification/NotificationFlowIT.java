package com.nivas.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import org.apache.kafka.clients.admin.NewTopic;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import com.jayway.jsonpath.JsonPath;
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

/**
 * A command that arrives twice is delivered once.
 *
 * <p>The two copies are separate events (a producer retrying after a timeout
 * mints a new event id), so the consumer inbox cannot catch them; only the
 * dedupe key can. That is exactly the case this test pins down.
 */
@RequiresDocker
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import({ Containers.Postgres.class, Containers.Redis.class, Containers.Kafka.class,
        NotificationFlowIT.TopicsConfig.class })
class NotificationFlowIT {

    private static final Duration WAIT = Duration.ofSeconds(30);

    @Autowired
    private KafkaTemplate<String, String> kafka;

    @Autowired
    private EventCodec codec;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private RecipientContacts contacts;

    @Autowired
    private com.nivas.common.SignedTokens signedTokens;

    @Test
    void aDuplicatedRequestIsDeliveredOnceAndLandsInTheRecipientsInbox() throws Exception {
        UUID seller = UUID.randomUUID();
        String dedupeKey = "lead:" + UUID.randomUUID() + ":owner";
        NotificationRequested request = new NotificationRequested(dedupeKey, "lead.new", seller, null, "IN_APP",
                Map.of("listingTitle", "2 BHK in Baner", "city", "Pune", "url", "/seller/leads"));

        publish(seller, request);
        publish(seller, request);
        // A sentinel behind the duplicate on the same partition: once it is
        // delivered, the duplicate has certainly been consumed too.
        String sentinelKey = "sentinel:" + UUID.randomUUID();
        publish(seller, new NotificationRequested(sentinelKey, "otp.login", null, "+919876543210", "SMS",
                Map.of("code", "482913", "expiresInMinutes", "10")));

        await().atMost(WAIT).untilAsserted(() -> assertThat(statusOf(sentinelKey)).isEqualTo("SENT"));

        assertThat(jdbc.sql("SELECT count(*) FROM notification_deliveries WHERE dedupe_key = :key")
                .param("key", dedupeKey).query(Long.class).single()).isEqualTo(1);
        assertThat(statusOf(dedupeKey)).isEqualTo("SENT");
        assertThat(jdbc.sql("SELECT count(*) FROM in_app_notifications WHERE recipient_id = :id")
                .param("id", seller).query(Long.class).single()).isEqualTo(1);

        // The OTP was sent, and its code did not stay behind in the log table.
        assertThat(jdbc.sql("SELECT params IS NULL FROM notification_deliveries WHERE dedupe_key = :key")
                .param("key", sentinelKey).query(Boolean.class).single()).isTrue();

        String sellerToken = TestTokens.bearer(TestTokens.user(seller, Role.OWNER));
        String body = mvc.perform(get("/api/v1/notifications").header("Authorization", sellerToken))
                .andExpect(status().isOk())
                // DEC-108 f (W3-QA1-BE3-1): a personal read is private and not stored.
                .andExpect(header().stringValues("Cache-Control", "private, no-store"))
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].title").value("New enquiry for 2 BHK in Baner"))
                .andExpect(jsonPath("$.content[0].link").value("/seller/leads"))
                .andReturn().getResponse().getContentAsString();
        String itemId = JsonPath.read(body, "$.content[0].id");

        mvc.perform(get("/api/v1/notifications/unread-count").header("Authorization", sellerToken))
                .andExpect(header().stringValues("Cache-Control", "private, no-store"))
                .andExpect(jsonPath("$.count").value(1));

        // Another user can neither see it nor mark it.
        String strangerToken = TestTokens.bearer(TestTokens.user(UUID.randomUUID(), Role.SEEKER));
        mvc.perform(get("/api/v1/notifications").header("Authorization", strangerToken))
                .andExpect(jsonPath("$.totalElements").value(0));
        mvc.perform(post("/api/v1/notifications/{id}/read", itemId).header("Authorization", strangerToken))
                .andExpect(status().isNotFound());

        mvc.perform(post("/api/v1/notifications/{id}/read", itemId).header("Authorization", sellerToken))
                .andExpect(status().isNoContent());
        mvc.perform(get("/api/v1/notifications/unread-count").header("Authorization", sellerToken))
                .andExpect(jsonPath("$.count").value(0));
    }

    /**
     * BE3-04: lead-service asks for a seller's lead alert once per channel (as
     * {@code LeadEvents} does); each becomes its own delivery to the seller's
     * replicated contacts, and the in-app one names the buyer.
     */
    @Test
    void aNewLeadAndARevealEachReachTheSellerInAppByEmailAndBySms() throws Exception {
        UUID seller = UUID.randomUUID();
        contacts.apply(new UserChanged(seller, "seller." + seller + "@example.test", "Ravi Kumar", "+919845000111",
                true, Role.OWNER, true, true, null, null, null), 1);

        for (String[] alert : new String[][] { { "lead.new", "owner", "New enquiry for 2 BHK in Baner" },
                { "lead.contact_revealed", "revealed", "A buyer viewed your number for 2 BHK in Baner" } }) {
            String leadId = UUID.randomUUID().toString();
            String key = "lead:" + leadId + ":" + alert[1];
            Map<String, String> params = Map.of("leadId", leadId, "listingTitle", "2 BHK in Baner", "city", "Pune",
                    "url", "/dashboard/leads", "leadName", "Meera Iyer", "leadPhone", "+919812300001");
            publish(seller, new NotificationRequested(key, alert[0], seller, null, "IN_APP", params));
            publish(seller, new NotificationRequested(key + ":email", alert[0], seller, null, "EMAIL", params));
            publish(seller, new NotificationRequested(key + ":sms", alert[0], seller, null, "SMS", params));

            await().atMost(WAIT).untilAsserted(() -> assertThat(jdbc.sql("""
                    SELECT channel || ':' || status FROM notification_deliveries
                    WHERE dedupe_key IN (:a, :b, :c) ORDER BY channel""")
                    .param("a", key).param("b", key + ":email").param("c", key + ":sms")
                    .query(String.class).list()).containsExactly("EMAIL:SENT", "IN_APP:SENT", "SMS:SENT"));
            assertThat(jdbc.sql("SELECT count(*) FROM notification_deliveries WHERE template = :t AND recipient_id = :r")
                    .param("t", alert[0]).param("r", seller).query(Long.class).single()).isEqualTo(3);
        }

        String body = mvc.perform(get("/api/v1/notifications").header("Authorization",
                        TestTokens.bearer(TestTokens.user(seller, Role.OWNER))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(2))
                .andReturn().getResponse().getContentAsString();
        assertThat(body).contains("New enquiry for 2 BHK in Baner", "A buyer viewed your number for 2 BHK in Baner",
                "Meera Iyer is interested", "Meera Iyer, a signed-in buyer", "/dashboard/leads");
    }

    /** BE3-17 (§3.16, UAT-228): category and channel choices decide what is sent; locked ones always are. */
    @Test
    void preferencesTurnOffACategoryButNeverReceiptsOrSecurity() throws Exception {
        UUID user = UUID.randomUUID();
        contacts.apply(new UserChanged(user, "prefs." + user + "@example.test", "Asha Rao", "+919845000222",
                true, Role.OWNER, true, true, null, null, null), 1);
        String token = TestTokens.bearer(TestTokens.user(user, Role.OWNER));

        mvc.perform(get("/api/v1/notifications/preferences").header("Authorization", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.categories[0].key").value("ALERTS"))
                .andExpect(jsonPath("$.categories[0].email").value(true))
                .andExpect(jsonPath("$.categories[0].sms").doesNotExist())
                .andExpect(jsonPath("$.categories[1].key").value("LISTING_UPDATES"))
                .andExpect(jsonPath("$.categories[2].key").value("TIPS_AND_OFFERS"))
                .andExpect(jsonPath("$.categories[2].email").value(false))
                .andExpect(jsonPath("$.categories[2].whatsapp").value(false))
                .andExpect(jsonPath("$.categories[3].key").value("TRANSACTIONAL"))
                .andExpect(jsonPath("$.categories[3].locked").value(true))
                .andExpect(jsonPath("$.categories[4].key").value("SECURITY"));

        // Listing updates by email off; an attempt to turn off a locked category is ignored.
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .put("/api/v1/notifications/preferences").header("Authorization", token)
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content("""
                                {"categories":[{"key":"LISTING_UPDATES","email":false},
                                 {"key":"TRANSACTIONAL","email":false,"inApp":false},
                                 {"key":"TIPS_AND_OFFERS","whatsapp":true}]}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.categories[1].email").value(false))
                .andExpect(jsonPath("$.categories[1].inApp").value(true))
                .andExpect(jsonPath("$.categories[2].whatsapp").value(true))
                .andExpect(jsonPath("$.categories[3].email").value(true));
        assertThat(jdbc.sql("""
                SELECT whatsapp_opted_in_at IS NOT NULL FROM notification_preferences
                WHERE user_id = :id AND category = 'TIPS_AND_OFFERS'""").param("id", user).query(Boolean.class)
                .single()).isTrue();

        String expiring = "expiring:" + UUID.randomUUID();
        String expiringInApp = expiring + ":inapp";
        String receipt = "receipt:" + UUID.randomUUID();
        String security = "security:" + UUID.randomUUID();
        Map<String, String> listing = Map.of("listingTitle", "2 BHK in Baner", "city", "Pune", "ref", "nvabc123");
        publish(user, new NotificationRequested(expiring, "listing.expiring", user, null, "EMAIL", listing));
        publish(user, new NotificationRequested(expiringInApp, "listing.expiring", user, null, "IN_APP", listing));
        publish(user, new NotificationRequested(receipt, "billing.receipt", user, null, "EMAIL",
                Map.of("packageName", "Boost", "amount", "499", "currency", "INR", "orderId", "o-1")));
        publish(user, new NotificationRequested(security, "auth.password_changed", user, null, "EMAIL", Map.of()));

        await().atMost(WAIT).untilAsserted(() -> {
            assertThat(statusOf(expiring)).isEqualTo("SKIPPED");
            assertThat(statusOf(expiringInApp)).isNotNull().isNotEqualTo("SKIPPED");
            assertThat(statusOf(receipt)).isNotNull().isNotEqualTo("SKIPPED");
            assertThat(statusOf(security)).isNotNull().isNotEqualTo("SKIPPED");
        });

        // One-click category unsubscribe (the token the listing-update email carries) turns only that category off.
        String unsubscribe = signedTokens.sign(com.nivas.common.SignedTokens.UNSUBSCRIBE,
                Map.of("c", "ALERTS", "r", user.toString()), com.nivas.common.SignedTokens.UNSUBSCRIBE_TTL);
        mvc.perform(post("/api/v1/notifications/preferences/unsubscribe").param("t", unsubscribe)
                        .contentType(org.springframework.http.MediaType.APPLICATION_FORM_URLENCODED)
                        .content("List-Unsubscribe=One-Click"))
                .andExpect(status().isNoContent());
        mvc.perform(post("/api/v1/notifications/preferences/unsubscribe")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"v1.forged.sig\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_token"));
        mvc.perform(get("/api/v1/notifications/preferences").header("Authorization", token))
                .andExpect(jsonPath("$.categories[0].email").value(false))
                .andExpect(jsonPath("$.categories[0].inApp").value(true))
                .andExpect(jsonPath("$.categories[1].email").value(false));
        mvc.perform(get("/api/v1/notifications/preferences")).andExpect(status().isUnauthorized());
    }

    private String statusOf(String dedupeKey) {
        return jdbc.sql("SELECT status FROM notification_deliveries WHERE dedupe_key = :key")
                .param("key", dedupeKey).query(String.class).optional().orElse(null);
    }

    private void publish(UUID key, NotificationRequested request) {
        kafka.send(Topics.NOTIFICATION, key.toString(), codec.write(
                codec.envelope(EventTypes.NOTIFICATION_REQUESTED, key.toString(), 0, request)));
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TopicsConfig {
        @Bean
        NewTopic notificationTopic() {
            return TopicBuilder.name(Topics.NOTIFICATION).partitions(1).build();
        }
    }
}
