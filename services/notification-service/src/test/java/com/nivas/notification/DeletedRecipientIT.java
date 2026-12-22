package com.nivas.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.NotificationRequested;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.events.UserChanged;
import com.nivas.contracts.identity.Role;
import com.nivas.messaging.EventCodec;
import com.nivas.notification.preferences.NotificationPreferences;
import com.nivas.notification.preferences.NotificationPreferences.CategoryPreference;
import com.nivas.notification.template.NotificationCategory;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;

/** Deleting an account deletes its messages and preferences, for good; a deactivation deletes nothing. */
@RequiresDocker
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import({ Containers.Postgres.class, Containers.Redis.class, Containers.Kafka.class,
        NotificationFlowIT.TopicsConfig.class })
class DeletedRecipientIT {

    private static final Duration WAIT = Duration.ofSeconds(30);

    @Autowired
    private KafkaTemplate<String, String> kafka;

    @Autowired
    private EventCodec codec;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private NotificationPreferences preferences;

    @Autowired
    private PlatformTransactionManager transactions;

    @Test
    void deletingAnAccountDeletesItsMessagesAndPreferencesAndDeactivatingDoesNot() {
        UUID leaver = UUID.randomUUID();
        UUID deactivated = UUID.randomUUID();
        UUID seller = UUID.randomUUID();
        for (UUID user : List.of(leaver, deactivated)) {
            userChanged(user, true, false, 1);
            await().atMost(WAIT).until(() -> count("recipient_contacts", "user_id", user) == 1);
            request(user, "alert:" + user, "saved_search.alert", Map.of("searchName", "2 BHK near my office"));
            preferences.update(user, List.of(new CategoryPreference("ALERTS", false, null, null, null, false)));
        }
        request(seller, "lead:" + leaver, "lead.new", Map.of("listingTitle", "2 BHK in Baner", "leadName", "Asha Rao"));
        await().atMost(WAIT).untilAsserted(() -> {
            assertThat(count("in_app_notifications", "recipient_id", leaver)).isEqualTo(1);
            assertThat(count("in_app_notifications", "recipient_id", deactivated)).isEqualTo(1);
            assertThat(count("in_app_notifications", "recipient_id", seller)).isEqualTo(1);
        });

        // Keyed apart, so wait for both rather than rely on one following the other.
        userChanged(deactivated, false, false, 2);
        userChanged(leaver, false, true, 2);
        await().atMost(WAIT).until(() -> disabled(deactivated) && disabled(leaver));

        assertThat(count("in_app_notifications", "recipient_id", leaver)).isZero();
        assertThat(count("notification_deliveries", "recipient_id", leaver)).isZero();
        assertThat(count("notification_preferences", "user_id", leaver)).isZero();
        assertThat(count("in_app_notifications", "recipient_id", deactivated)).isEqualTo(1);
        assertThat(count("notification_deliveries", "recipient_id", deactivated)).isEqualTo(1);
        assertThat(count("notification_preferences", "user_id", deactivated)).isEqualTo(1);
        // Enquiries already sent stay with their seller.
        assertThat(count("in_app_notifications", "recipient_id", seller)).isEqualTo(1);

        // A late alert, a token that outlives the account and an old unsubscribe link store nothing.
        request(leaver, "late:" + leaver, "saved_search.alert", Map.of("searchName", "2 BHK near my office"));
        request(deactivated, "late:" + deactivated, "saved_search.alert", Map.of("searchName", "Pune"));
        await().atMost(WAIT).until(() -> count("notification_deliveries", "recipient_id", deactivated) == 2);
        assertThat(count("notification_deliveries", "recipient_id", leaver)).isZero();
        preferences.emailOff(leaver, NotificationCategory.ALERTS);
        assertThat(count("notification_preferences", "user_id", leaver)).isZero();
    }

    /** The preferences are written and not committed yet: the deletion waits for them, and deletes them. */
    @Test
    void aWriteUnderWayWhenTheAccountIsDeletedDoesNotSurvive() throws Exception {
        UUID user = UUID.randomUUID();
        userChanged(user, true, false, 1);
        await().atMost(WAIT).until(() -> count("recipient_contacts", "user_id", user) == 1);
        CountDownLatch written = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        CompletableFuture<Void> writer = CompletableFuture.runAsync(
                () -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                    preferences.emailOff(user, NotificationCategory.ALERTS);
                    written.countDown();
                    try {
                        commit.await(40, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                }));
        try {
            assertThat(written.await(10, TimeUnit.SECONDS)).isTrue();
            userChanged(user, false, true, 2);
            await().atMost(WAIT).until(() -> jdbc.sql(
                    "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'")
                    .query(Long.class).single() == 1);
        } finally {
            commit.countDown();
        }
        writer.get(10, TimeUnit.SECONDS);
        await().atMost(WAIT).until(() -> disabled(user));
        assertThat(count("notification_preferences", "user_id", user)).isZero();
    }

    private boolean disabled(UUID user) {
        return !jdbc.sql("SELECT enabled FROM recipient_contacts WHERE user_id = :u").param("u", user)
                .query(Boolean.class).single();
    }

    private long count(String table, String column, UUID user) {
        return jdbc.sql("SELECT count(*) FROM " + table + " WHERE " + column + " = :u").param("u", user)
                .query(Long.class).single();
    }

    private void request(UUID recipient, String dedupeKey, String template, Map<String, String> params) {
        kafka.send(Topics.NOTIFICATION, recipient.toString(), codec.write(codec.envelope(
                EventTypes.NOTIFICATION_REQUESTED, recipient.toString(), 0,
                new NotificationRequested(dedupeKey, template, recipient, null, "IN_APP", params))));
    }

    private void userChanged(UUID user, boolean enabled, boolean deleted, long version) {
        kafka.send(Topics.USER, user.toString(), codec.write(codec.envelope(EventTypes.USER_UPDATED, user.toString(),
                version, new UserChanged(user, enabled ? user + "@example.test" : null,
                        deleted ? "Deleted user" : "Asha Rao", null, false, Role.SEEKER, enabled, false, null, null,
                        null, deleted))));
    }
}
