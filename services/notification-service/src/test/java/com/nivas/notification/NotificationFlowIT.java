package com.nivas.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].title").value("New enquiry for 2 BHK in Baner"))
                .andExpect(jsonPath("$.content[0].link").value("/seller/leads"))
                .andReturn().getResponse().getContentAsString();
        String itemId = JsonPath.read(body, "$.content[0].id");

        mvc.perform(get("/api/v1/notifications/unread-count").header("Authorization", sellerToken))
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
