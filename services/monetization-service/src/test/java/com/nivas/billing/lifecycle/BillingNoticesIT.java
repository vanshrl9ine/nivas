package com.nivas.billing.lifecycle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.RestClient;

import com.nivas.billing.gateway.MockPaymentGateway;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.identity.Role;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.messaging.EventCodec;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Plan and quota notices (BE2-22, F-32, UAT-227 billing part), read from the
 * outbox, which is the contract this service controls. Boost notices are in
 * {@code DeliveryReportIT}, which has analytics' stand-in. Same context as
 * {@code BillingFlowIT}.
 */
@RequiresDocker
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({ Containers.Postgres.class, Containers.Kafka.class })
class BillingNoticesIT {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final String TRIGGER = "/api/v1/admin/billing/jobs/plan-expiry/run";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    MockPaymentGateway gateway;

    @Autowired
    KafkaTemplate<String, String> kafka;

    @Autowired
    EventCodec codec;

    RestClient http;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(status -> true, (req, res) -> { })
                .build();
    }

    @Test
    void aPaidPlanEndingWithinSevenDaysIsAnnouncedOnceAndTheFreeTierNever() {
        UUID seller = UUID.randomUUID();
        buyAndPay(seller, "LISTING_5");
        Instant endsAt = Instant.now().plus(Duration.ofDays(3));
        // Backdated (T-27): the plan started 27 days ago and ends in three.
        jdbc.update("UPDATE subscriptions SET started_at = ?, expires_at = ? WHERE user_id = ? AND status = 'ACTIVE'",
                java.sql.Timestamp.from(endsAt.minus(Duration.ofDays(30))), java.sql.Timestamp.from(endsAt), seller);

        UUID freeUser = UUID.randomUUID();
        assertThat(get("/api/v1/me/entitlements", freeUser, Role.OWNER).getStatusCode().value()).isEqualTo(200);
        jdbc.update("UPDATE subscriptions SET expires_at = now() + interval '2 days' WHERE user_id = ?", freeUser);

        assertThat(post(TRIGGER, UUID.randomUUID(), Role.OWNER).getStatusCode().value()).isEqualTo(403);
        ResponseEntity<JsonNode> run = post(TRIGGER, UUID.randomUUID(), Role.ADMIN);
        assertThat(run.getStatusCode().value()).isEqualTo(202);
        assertThat(run.getBody().path("job").asString()).isEqualTo("plan-expiry");
        assertThat(run.getBody().path("notified").asInt()).isPositive();

        List<JsonNode> notices = notices(seller, BillingNotices.PLAN_EXPIRING);
        assertThat(notices).hasSize(1);
        JsonNode params = notices.getFirst().path("params");
        assertThat(params.path("packageName").asString()).isNotBlank();
        assertThat(params.path("packageCode").asString()).isEqualTo("LISTING_5");
        assertThat(params.path("expiresOn").asString()).isEqualTo(LocalDate.ofInstant(endsAt, IST).toString());
        assertThat(notices.getFirst().path("recipientId").asString()).isEqualTo(seller.toString());
        // On EMAIL as well as IN_APP (§3.17, B2-W2-5).
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM outbox_events WHERE event_type = ? AND aggregate_id = ?
                  AND payload::jsonb #>> '{payload,template}' = ? AND payload::jsonb #>> '{payload,channel}' = 'EMAIL'
                """, Long.class, EventTypes.NOTIFICATION_REQUESTED, seller.toString(), BillingNotices.PLAN_EXPIRING))
                .isEqualTo(1);

        // Run again, by trigger and by the scheduled sweep: still one.
        assertThat(post(TRIGGER, UUID.randomUUID(), Role.ADMIN).getStatusCode().value()).isEqualTo(202);
        assertThat(notices(seller, BillingNotices.PLAN_EXPIRING)).hasSize(1);
        assertThat(notices(freeUser, BillingNotices.PLAN_EXPIRING)).isEmpty();
    }

    @Test
    void fillingAPaidPlanIsAnnouncedOnceAndRoomToSpareOrTheFreeTierIsNot() {
        UUID seller = UUID.randomUUID();
        buyAndPay(seller, "LISTING_5");
        List<UUID> homes = new java.util.ArrayList<>();
        for (int i = 0; i < 4; i++) {
            UUID listing = UUID.randomUUID();
            homes.add(listing);
            publishActive(listing, seller);
        }
        homes.forEach(this::awaitReplica);
        assertThat(notices(seller, BillingNotices.QUOTA_REACHED)).as("four of five: room to spare").isEmpty();

        // The fifth fills it.
        UUID fifth = UUID.randomUUID();
        publishActive(fifth, seller);
        await().atMost(Duration.ofSeconds(30)).until(() -> !notices(seller, BillingNotices.QUOTA_REACHED).isEmpty());
        JsonNode notice = notices(seller, BillingNotices.QUOTA_REACHED).getFirst();
        assertThat(notice.path("params").path("packageCode").asString()).isEqualTo("LISTING_5");
        assertThat(notice.path("params").path("listingsAllowed").asString()).isEqualTo("5");
        assertThat(notice.path("params").path("packageName").asString()).isNotBlank();

        // One goes off the market and comes back: still one notice for this plan.
        publish(fifth, seller, 2, PropertyStatus.RENTED);
        await().atMost(Duration.ofSeconds(30)).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM listing_ref WHERE id = ? AND status = 'RENTED'", Long.class, fifth) == 1);
        publish(fifth, seller, 3, PropertyStatus.ACTIVE);
        awaitReplica(fifth);
        assertThat(notices(seller, BillingNotices.QUOTA_REACHED)).hasSize(1);

        // The free tier's one listing earns no upsell mail.
        UUID free = UUID.randomUUID();
        UUID only = UUID.randomUUID();
        publishActive(only, free);
        awaitReplica(only);
        assertThat(notices(free, BillingNotices.QUOTA_REACHED)).isEmpty();
    }

    // ------------------------------------------------------------------------------------------ helpers

    private List<JsonNode> notices(UUID user, String template) {
        return jdbc.queryForList("""
                SELECT payload::text FROM outbox_events WHERE event_type = ? AND aggregate_id = ?
                """, String.class, EventTypes.NOTIFICATION_REQUESTED, user.toString()).stream()
                .map(row -> objectMapper.readTree(row).path("payload"))
                .filter(payload -> template.equals(payload.path("template").asString()))
                .filter(payload -> "IN_APP".equals(payload.path("channel").asString()))
                .toList();
    }

    private void awaitReplica(UUID listing) {
        await().atMost(Duration.ofSeconds(30)).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM listing_ref WHERE id = ? AND status = 'ACTIVE'", Long.class, listing) == 1);
    }

    private void publishActive(UUID id, UUID owner) {
        publish(id, owner, 1, PropertyStatus.ACTIVE);
    }

    private void publish(UUID id, UUID owner, long version, PropertyStatus status) {
        Instant now = Instant.now();
        ListingSnapshot snapshot = new ListingSnapshot(id, version, owner, status,
                "A notice test home", null, null, null, null, null, null, null, List.of(),
                null, null, null, null, null, null, null, null,
                new BigDecimal("5000000"), null, null, null, null, false,
                null, "test-locality", "Test Locality", "Noticepur", "Karnataka", null, null, null, null,
                null, false, 0, 0, null, 0,
                null, now, null, now, now);
        kafka.send(Topics.LISTING, id.toString(),
                codec.write(codec.envelope(EventTypes.LISTING_CHANGED, id.toString(), version, snapshot))).join();
    }

    private void buyAndPay(UUID user, String code) {
        ResponseEntity<JsonNode> checkout = http.post().uri("/api/v1/checkout")
                .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.user(user, Role.OWNER)))
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("packageCode", code))
                .retrieve().toEntity(JsonNode.class);
        assertThat(checkout.getStatusCode().value()).as("%s", checkout.getBody()).isEqualTo(201);
        String body = """
                {"id":"evt_%s","event":"payment.captured","payload":{"payment":{"entity":\
                {"id":"pay_%s","order_id":"%s"}}}}"""
                .formatted(UUID.randomUUID(), UUID.randomUUID().toString().substring(0, 12),
                        checkout.getBody().path("gateway").path("gatewayOrderId").asString());
        ResponseEntity<JsonNode> paid = http.post().uri("/api/v1/payments/webhook")
                .contentType(MediaType.APPLICATION_JSON).header("X-Nivas-Signature", gateway.signForTesting(body))
                .body(body).retrieve().toEntity(JsonNode.class);
        assertThat(paid.getBody().path("fulfilled").asBoolean()).as("%s", paid.getBody()).isTrue();
    }

    private ResponseEntity<JsonNode> get(String path, UUID user, Role role) {
        return http.get().uri(path).header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.user(user, role)))
                .retrieve().toEntity(JsonNode.class);
    }

    private ResponseEntity<JsonNode> post(String path, UUID user, Role role) {
        return http.post().uri(path).header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.user(user, role)))
                .retrieve().toEntity(JsonNode.class);
    }
}
