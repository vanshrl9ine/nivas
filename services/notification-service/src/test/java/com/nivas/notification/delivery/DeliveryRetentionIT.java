package com.nivas.notification.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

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
import org.springframework.transaction.support.TransactionTemplate;

import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.NotificationRequested;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.identity.Role;
import com.nivas.messaging.EventCodec;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;

/** The privacy policy's 24 months for the copies of an enquiry kept here, and that forgetting one never re-sends it. */
@RequiresDocker
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import({ Containers.Postgres.class, Containers.Redis.class, Containers.Kafka.class,
        DeliveryRetentionIT.TopicsConfig.class })
class DeliveryRetentionIT {

    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final Instant LIMIT = OffsetDateTime.now(ZoneOffset.UTC).minusMonths(24).toInstant();
    private static final Instant TOO_OLD = LIMIT.minus(Duration.ofHours(1));
    private static final Instant RECENT_ENOUGH = LIMIT.plus(Duration.ofHours(1));

    @Autowired
    DeliveryRetentionJob job;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    TransactionTemplate transactions;

    @Autowired
    KafkaTemplate<String, String> kafka;

    @Autowired
    EventCodec codec;

    @Autowired
    MockMvc mvc;

    @Test
    void oldDeliveriesGoInEveryStateWithTheirInboxItemsAndTheFeedCarriesOn() throws Exception {
        UUID seller = UUID.randomUUID();
        for (String status : new String[] { "QUEUED", "SENT", "FAILED", "DEAD", "SKIPPED" }) {
            inboxItem(delivery(seller, status, TOO_OLD), seller, "Old Buyer");
        }
        UUID kept = delivery(seller, "SENT", RECENT_ENOUGH);
        inboxItem(kept, seller, "Kept Buyer");

        job.run();

        assertThat(jdbc.sql("SELECT id FROM notification_deliveries WHERE recipient_id = :id").param("id", seller)
                .query(UUID.class).list()).containsExactly(kept);
        String token = TestTokens.bearer(TestTokens.user(seller, Role.OWNER));
        mvc.perform(get("/api/v1/notifications").header("Authorization", token)).andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].body").value("Kept Buyer is interested"));
        mvc.perform(get("/api/v1/notifications/unread-count").header("Authorization", token))
                .andExpect(jsonPath("$.count").value(1));
    }

    /** The dedupe key is gone, so a redelivered event is refused by the inbox instead. */
    @Test
    void anEventRedeliveredAfterItsDeliveryIsGoneIsNotSentAgain() {
        UUID seller = UUID.randomUUID();
        String key = "lead:" + UUID.randomUUID() + ":owner";
        String event = codec.write(codec.envelope(EventTypes.NOTIFICATION_REQUESTED, seller.toString(), 0,
                new NotificationRequested(key, "lead.new", seller, null, "IN_APP",
                        Map.of("leadName", "Old Buyer", "leadPhone", "9812300000", "listingTitle", "2 BHK"))));
        kafka.send(Topics.NOTIFICATION, seller.toString(), event);
        await().atMost(WAIT).untilAsserted(() -> assertThat(statusOf(key)).isEqualTo("SENT"));
        jdbc.sql("UPDATE notification_deliveries SET created_at = :old WHERE dedupe_key = :key")
                .param("old", Timestamp.from(TOO_OLD)).param("key", key).update();

        job.run();
        assertThat(statusOf(key)).isNull();

        kafka.send(Topics.NOTIFICATION, seller.toString(), event);
        // Behind it on the same partition: once this is sent, the redelivery has been consumed.
        String sentinel = "sentinel:" + UUID.randomUUID();
        kafka.send(Topics.NOTIFICATION, seller.toString(), codec.write(codec.envelope(
                EventTypes.NOTIFICATION_REQUESTED, seller.toString(), 0, new NotificationRequested(sentinel,
                        "lead.new", UUID.randomUUID(), null, "IN_APP", Map.of("listingTitle", "2 BHK")))));
        await().atMost(WAIT).untilAsserted(() -> assertThat(statusOf(sentinel)).isEqualTo("SENT"));

        assertThat(statusOf(key)).isNull();
        assertThat(jdbc.sql("SELECT count(*) FROM in_app_notifications WHERE recipient_id = :id")
                .param("id", seller).query(Long.class).single()).isZero();
    }

    @Test
    void aBacklogIsClearedByTwoPodsAtOnceWithoutWaitingForALockedRow() {
        UUID seller = UUID.randomUUID();
        UUID locked = delivery(seller, "SENT", TOO_OLD.minus(Duration.ofDays(1)));
        jdbc.sql("""
                INSERT INTO notification_deliveries (dedupe_key, template, channel, recipient_id, status, created_at)
                SELECT 'old:' || gen_random_uuid(), 'lead.new', 'EMAIL', :id, 'SENT', :old
                FROM generate_series(1, :count)
                """)
                .param("id", seller).param("old", Timestamp.from(TOO_OLD))
                .param("count", 2 * DeliveryRetentionJob.BATCH_SIZE + 1).update();

        transactions.executeWithoutResult(status -> {
            jdbc.sql("SELECT id FROM notification_deliveries WHERE id = :id FOR UPDATE").param("id", locked)
                    .query(UUID.class).single();
            CompletableFuture<Void> one = CompletableFuture.runAsync(job::run);
            CompletableFuture<Void> two = CompletableFuture.runAsync(job::run);
            CompletableFuture.allOf(one, two).orTimeout(30, TimeUnit.SECONDS).join();
        });

        assertThat(jdbc.sql("SELECT id FROM notification_deliveries WHERE recipient_id = :id").param("id", seller)
                .query(UUID.class).list()).containsExactly(locked);
    }

    private UUID delivery(UUID recipient, String status, Instant createdAt) {
        return jdbc.sql("""
                INSERT INTO notification_deliveries (dedupe_key, template, channel, recipient_id, params, status,
                        created_at)
                VALUES (:key, 'lead.new', 'IN_APP', :recipient, '{"leadPhone": "9812300000"}', :status, :createdAt)
                RETURNING id
                """)
                .param("key", "lead:" + UUID.randomUUID() + ":owner").param("recipient", recipient)
                .param("status", status).param("createdAt", Timestamp.from(createdAt))
                .query(UUID.class).single();
    }

    private void inboxItem(UUID delivery, UUID recipient, String buyer) {
        jdbc.sql("""
                INSERT INTO in_app_notifications (recipient_id, delivery_id, template, title, body)
                VALUES (:recipient, :delivery, 'lead.new', 'New enquiry', :body)
                """)
                .param("recipient", recipient).param("delivery", delivery).param("body", buyer + " is interested")
                .update();
    }

    private String statusOf(String dedupeKey) {
        return jdbc.sql("SELECT status FROM notification_deliveries WHERE dedupe_key = :key")
                .param("key", dedupeKey).query(String.class).optional().orElse(null);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TopicsConfig {
        @Bean
        NewTopic notificationTopic() {
            return TopicBuilder.name(Topics.NOTIFICATION).partitions(1).build();
        }
    }
}
