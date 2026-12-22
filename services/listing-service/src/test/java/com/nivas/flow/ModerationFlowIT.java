package com.nivas.flow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.events.UserChanged;
import com.nivas.contracts.identity.Role;
import com.nivas.messaging.EventCodec;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;

import tools.jackson.databind.JsonNode;

/**
 * Moderation (§3.13, F-25, BE1-15; UAT-213..UAT-216): the queues, takedown and
 * restore with their notices and audit trail, dismissal, the new-seller queue
 * and the acknowledgement SLA. The SLA is set to one second here through its
 * environment variable, so "overdue" can be seen without waiting a day.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({ Containers.Postgres.class, Containers.Kafka.class, Containers.Redis.class })
@ActiveProfiles("test")
@RequiresDocker
class ModerationFlowIT {

    static final Duration TIMEOUT = Duration.ofSeconds(30);
    static final AtomicInteger IPS = new AtomicInteger(1 << 20);

    @DynamicPropertySource
    static void ackSla(DynamicPropertyRegistry registry) {
        registry.add("NIVAS_REPORT_ACK_SLA", () -> "PT1S");
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    KafkaTemplate<String, String> kafka;

    @Autowired
    EventCodec codec;

    RestClient http;
    UUID adminId;
    String admin;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { })
                .build();
        adminId = UUID.randomUUID();
        admin = TestTokens.bearer(TestTokens.user(adminId, Role.ADMIN));
    }

    @Test
    void everyRouteIsForAdminsOnly() {
        Listing listing = live(user(Role.OWNER, true));
        UUID id = listing.id();
        List<Object[]> routes = List.of(
                new Object[] { HttpMethod.GET, "/api/v1/admin/moderation/queue?type=REPORTS", null },
                new Object[] { HttpMethod.GET, "/api/v1/admin/moderation/audit?listingId=" + id, null },
                new Object[] { HttpMethod.POST, "/api/v1/admin/listings/" + id + "/acknowledge", null },
                new Object[] { HttpMethod.POST, "/api/v1/admin/listings/" + id + "/takedown",
                        Map.of("reasonCode", "FRAUD") },
                new Object[] { HttpMethod.POST, "/api/v1/admin/listings/" + id + "/restore", null },
                new Object[] { HttpMethod.POST, "/api/v1/admin/listings/" + id + "/reports/dismiss", Map.of() });
        for (Object[] route : routes) {
            for (Role role : List.of(Role.OWNER, Role.AGENT, Role.SEEKER)) {
                String token = role == Role.OWNER ? listing.owner().token()
                        : TestTokens.bearer(TestTokens.user(UUID.randomUUID(), role));
                assertThat(call((HttpMethod) route[0], (String) route[1], route[2], token).getStatusCode())
                        .as("%s %s as %s", route[0], route[1], role).isEqualTo(HttpStatus.FORBIDDEN);
            }
            assertThat(call((HttpMethod) route[0], (String) route[1], route[2], null).getStatusCode())
                    .as("%s %s anonymously", route[0], route[1]).isEqualTo(HttpStatus.UNAUTHORIZED);
        }
        // None of that changed anything.
        assertThat(status(id)).isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM moderation_audit WHERE property_id = ?", Long.class, id))
                .isZero();
    }

    @Test
    void takedownRemovesTheListingTellsEveryoneAndRestoreBringsItBack() {
        Listing listing = live(user(Role.OWNER, true));
        User reporterA = user(Role.SEEKER, false);
        User reporterB = user(Role.SEEKER, true);
        report(listing.id(), reporterA, "FRAUD_ADVANCE_PAYMENT");
        report(listing.id(), reporterB, "FRAUD_ADVANCE_PAYMENT");
        report(listing.id(), null, "WRONG_PRICE");

        JsonNode queued = inQueue("REPORTS", listing.id());
        assertThat(queued).isNotNull();
        assertThat(queued.get("openReports").asLong()).isEqualTo(3);
        assertThat(queued.get("listing").get("ref").asString()).isEqualTo(listing.ref());
        assertThat(queued.get("reasons").get(0).get("reason").asString()).isEqualTo("FRAUD_ADVANCE_PAYMENT");
        assertThat(queued.get("reasons").get(0).get("count").asLong()).isEqualTo(2);

        ResponseEntity<JsonNode> takedown = call(HttpMethod.POST, "/api/v1/admin/listings/" + listing.id()
                + "/takedown", Map.of("reasonCode", "FRAUD", "note", "Deposit scam, confirmed by phone"), admin);
        assertThat(takedown.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(takedown.getBody().get("id").asString()).isEqualTo(listing.id().toString());
        assertThat(takedown.getBody().get("status").asString()).isEqualTo("ARCHIVED");

        // Publicly gone (410), and the resolver says so.
        assertThat(http.get().uri("/api/v1/seo/listings/{ref}", listing.ref()).retrieve().toBodilessEntity()
                .getStatusCode()).isEqualTo(HttpStatus.GONE);
        JsonNode resolved = http.get().uri("/api/v1/seo/listings/resolve?ref={ref}", listing.ref()).retrieve()
                .body(JsonNode.class);
        assertThat(resolved.get("state").asString()).isEqualTo("GONE");
        assertThat(jdbc.queryForObject("SELECT takedown_reason FROM properties WHERE id = ?", String.class,
                listing.id())).isEqualTo("FRAUD");
        assertThat(latest(listing.id(), EventTypes.LISTING_CHANGED).get("status").asString()).isEqualTo("ARCHIVED");

        // The reports are closed as actioned, and the listing leaves the queue.
        assertThat(jdbc.queryForList("SELECT DISTINCT status FROM listing_reports WHERE property_id = ?",
                String.class, listing.id())).containsExactly("ACTIONED");
        assertThat(inQueue("REPORTS", listing.id())).isNull();

        // The seller is told why, with the policy and how to appeal.
        // B1-W2-7: in the app and by email, each with its own dedupe key.
        List<JsonNode> sellerNotices = notices(listing.id(), "moderation.takedown");
        assertThat(sellerNotices).extracting(n -> n.get("channel").asString())
                .containsExactlyInAnyOrder("IN_APP", "EMAIL");
        assertThat(sellerNotices).extracting(n -> n.get("dedupeKey").asString()).doesNotHaveDuplicates();
        assertThat(sellerNotices).allSatisfy(n -> assertThat(n.get("recipientId").asString())
                .isEqualTo(listing.owner().id().toString()));
        JsonNode notice = sellerNotices.getFirst();
        assertThat(notice.get("channel").asString()).isEqualTo("IN_APP");
        JsonNode params = notice.get("params");
        assertThat(params.get("listingId").asString()).isEqualTo(listing.id().toString());
        assertThat(params.get("reasonCode").asString()).isEqualTo("FRAUD");
        assertThat(params.get("reason").asString()).isNotBlank();
        assertThat(params.get("policyUrl").asString()).isEqualTo("/listing-policy");
        assertThat(params.get("appealUrl").asString()).isEqualTo("/grievances");
        // The moderator's internal note is not sent to the seller.
        assertThat(notice.toString()).doesNotContain("Deposit scam");

        // Each signed-in reporter hears the outcome, once; anonymous ones cannot be reached.
        List<JsonNode> outcomes = notices(listing.id(), "moderation.report_outcome");
        assertThat(outcomes).extracting(n -> n.get("recipientId").asString())
                .containsExactlyInAnyOrder(reporterA.id().toString(), reporterB.id().toString());
        assertThat(outcomes).allSatisfy(n -> {
            assertThat(n.get("params").get("outcome").asString()).isEqualTo("ACTION_TAKEN");
            assertThat(n.get("params").get("outcomeText").asString()).isEqualTo("Action taken");
        });

        // The seller cannot put it back themselves.
        assertThat(http.patch().uri("/api/v1/properties/{id}/status", listing.id())
                .header("Authorization", listing.owner().token()).body(Map.of("status", "ACTIVE")).retrieve()
                .toBodilessEntity().getStatusCode().is2xxSuccessful()).isFalse();
        assertThat(status(listing.id())).isEqualTo("ARCHIVED");

        // An admin can.
        ResponseEntity<JsonNode> restored = call(HttpMethod.POST, "/api/v1/admin/listings/" + listing.id()
                + "/restore", null, admin);
        assertThat(restored.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(restored.getBody().get("id").asString()).isEqualTo(listing.id().toString());
        assertThat(restored.getBody().get("status").asString()).isEqualTo("ACTIVE");
        Map<String, Object> row = jdbc.queryForMap("SELECT status, closed_at, closed_reason, takedown_reason, "
                + "expires_at > now() AS fresh FROM properties WHERE id = ?", listing.id());
        assertThat(row.get("status")).isEqualTo("ACTIVE");
        assertThat(row.get("closed_at")).isNull();
        assertThat(row.get("closed_reason")).isNull();
        assertThat(row.get("takedown_reason")).isNull();
        assertThat(row.get("fresh")).isEqualTo(true);
        assertThat(http.get().uri("/api/v1/seo/listings/{ref}", listing.ref()).retrieve().toBodilessEntity()
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        // Nothing to restore a second time.
        assertThat(call(HttpMethod.POST, "/api/v1/admin/listings/" + listing.id() + "/restore", null, admin)
                .getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        // Every action is in the audit trail, oldest first, with who did it.
        JsonNode audit = call(HttpMethod.GET, "/api/v1/admin/moderation/audit?listingId=" + listing.id(), null,
                admin).getBody();
        assertThat(audit).hasSize(2);
        assertThat(audit.get(0).get("action").asString()).isEqualTo("TAKEDOWN");
        assertThat(audit.get(0).get("reasonCode").asString()).isEqualTo("FRAUD");
        assertThat(audit.get(0).get("note").asString()).isEqualTo("Deposit scam, confirmed by phone");
        assertThat(audit.get(0).get("adminId").asString()).isEqualTo(adminId.toString());
        assertThat(audit.get(1).get("action").asString()).isEqualTo("RESTORE");
        assertThat(Instant.parse(audit.get(0).get("at").asString()))
                .isBeforeOrEqualTo(Instant.parse(audit.get(1).get("at").asString()));
    }

    @Test
    void dismissingLeavesTheListingLiveAndTellsReportersNoAction() {
        Listing listing = live(user(Role.OWNER, true));
        User reporter = user(Role.SEEKER, false);
        report(listing.id(), reporter, "WRONG_PRICE");
        report(listing.id(), null, "WRONG_PRICE");

        assertThat(call(HttpMethod.POST, "/api/v1/admin/listings/" + listing.id() + "/reports/dismiss",
                Map.of("note", "Price checked with the seller"), admin).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);

        assertThat(status(listing.id())).isEqualTo("ACTIVE");
        assertThat(jdbc.queryForList("SELECT DISTINCT status FROM listing_reports WHERE property_id = ?",
                String.class, listing.id())).containsExactly("DISMISSED");
        assertThat(inQueue("REPORTS", listing.id())).isNull();
        List<JsonNode> outcomes = notices(listing.id(), "moderation.report_outcome");
        assertThat(outcomes).hasSize(1);
        assertThat(outcomes.getFirst().get("recipientId").asString()).isEqualTo(reporter.id().toString());
        assertThat(outcomes.getFirst().get("params").get("outcome").asString()).isEqualTo("NO_ACTION");
        assertThat(outcomes.getFirst().get("params").get("outcomeText").asString()).isEqualTo("No action");
        assertThat(notices(listing.id(), "moderation.takedown")).isEmpty();

        JsonNode audit = call(HttpMethod.GET, "/api/v1/admin/moderation/audit?listingId=" + listing.id(), null,
                admin).getBody();
        assertThat(audit).hasSize(1);
        assertThat(audit.get(0).get("action").asString()).isEqualTo("DISMISS");
        assertThat(audit.get(0).get("note").asString()).isEqualTo("Price checked with the seller");
    }

    /**
     * Review B1-W3-1: a seller can edit a listing while it is hidden; a moderator
     * putting it back live runs the publish checks, and a refusal changes nothing.
     */
    @Test
    void contactDetailsAddedWhileHiddenKeepItOffTheSite() {
        Listing listing = live(user(Role.OWNER, true));
        for (int i = 0; i < 3; i++) {
            report(listing.id(), user(Role.SEEKER, true), "WRONG_PRICE");
        }
        assertThat(status(listing.id())).isEqualTo("PENDING_REVIEW");
        Map<String, Object> withPhone = new HashMap<>(listingBody());
        withPhone.put("description", "Sunny flat, quiet street. Call 98765 43210 for a visit.");
        assertThat(call(HttpMethod.PUT, "/api/v1/properties/" + listing.id(), withPhone,
                listing.owner().token()).getStatusCode()).isEqualTo(HttpStatus.OK);

        for (String action : List.of("/reports/dismiss", "/restore")) {
            ResponseEntity<JsonNode> refused = call(HttpMethod.POST, "/api/v1/admin/listings/" + listing.id() + action,
                    action.equals("/restore") ? null : Map.of(), admin);
            assertThat(refused.getStatusCode()).as(action).isEqualTo(HttpStatus.CONFLICT);
            assertThat(refused.getBody().get("code").asString()).isEqualTo("publish_check_failed");
            assertThat(refused.getBody().get("errors").get(0).get("code").asString())
                    .isEqualTo("contact_details_in_text");
            assertThat(status(listing.id())).isEqualTo("PENDING_REVIEW");
            assertThat(jdbc.queryForObject("SELECT held_for_review_at IS NOT NULL FROM properties WHERE id = ?",
                    Boolean.class, listing.id())).isTrue();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM listing_reports WHERE property_id = ? AND status = 'OPEN'",
                Long.class, listing.id())).isEqualTo(3);

        assertThat(call(HttpMethod.PUT, "/api/v1/properties/" + listing.id(), listingBody(),
                listing.owner().token()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(call(HttpMethod.POST, "/api/v1/admin/listings/" + listing.id() + "/reports/dismiss", Map.of(),
                admin).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(status(listing.id())).isEqualTo("ACTIVE");
    }

    /** Review B1-W2-5: dismissing the reports that hid a listing puts it back live and tells its seller. */
    @Test
    void dismissingTheReportsOnAHiddenListingPutsItBack() {
        Listing listing = live(user(Role.OWNER, true));
        List<User> reporters = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            reporters.add(user(Role.SEEKER, true));
            report(listing.id(), reporters.getLast(), "WRONG_PRICE");
        }
        assertThat(status(listing.id())).isEqualTo("PENDING_REVIEW");

        assertThat(call(HttpMethod.POST, "/api/v1/admin/listings/" + listing.id() + "/reports/dismiss",
                Map.of("note", "Price is right"), admin).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        assertThat(status(listing.id())).isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject("SELECT held_for_review_at IS NULL FROM properties WHERE id = ?",
                Boolean.class, listing.id())).isTrue();
        assertThat(latest(listing.id(), EventTypes.LISTING_CHANGED).get("status").asString()).isEqualTo("ACTIVE");
        assertThat(http.get().uri("/api/v1/seo/listings/{ref}", listing.ref()).retrieve().toBodilessEntity()
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        List<JsonNode> outcomes = notices(listing.id(), "moderation.report_outcome");
        assertThat(outcomes).extracting(n -> n.get("recipientId").asString()).contains(
                listing.owner().id().toString(), reporters.get(0).id().toString());
        JsonNode audit = call(HttpMethod.GET, "/api/v1/admin/moderation/audit?listingId=" + listing.id(), null,
                admin).getBody();
        assertThat(audit.valueStream().map(a -> a.get("action").asString())).containsExactly("DISMISS", "RESTORE");
    }

    @Test
    void restoringAListingThatReportsHidDismissesThoseReports() {
        Listing listing = live(user(Role.OWNER, true));
        List<User> reporters = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            reporters.add(user(Role.SEEKER, true));
            report(listing.id(), reporters.getLast(), "FRAUD_ADVANCE_PAYMENT");
        }
        assertThat(status(listing.id())).isEqualTo("PENDING_REVIEW");

        ResponseEntity<JsonNode> restored = call(HttpMethod.POST, "/api/v1/admin/listings/" + listing.id()
                + "/restore", null, admin);
        assertThat(restored.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(restored.getBody().get("status").asString()).isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject("SELECT held_for_review_at FROM properties WHERE id = ?", Instant.class,
                listing.id())).isNull();
        assertThat(jdbc.queryForList("SELECT DISTINCT status FROM listing_reports WHERE property_id = ?",
                String.class, listing.id())).containsExactly("DISMISSED");
        assertThat(notices(listing.id(), "moderation.report_outcome")).hasSize(3);
        // One more report does not hide it again straight away.
        report(listing.id(), user(Role.SEEKER, true), "OTHER");
        assertThat(status(listing.id())).isEqualTo("ACTIVE");
    }

    /** B1-W2-9: a home that was sold before the takedown comes back as sold, not into search. */
    @Test
    void aSoldListingIsRestoredAsSold() {
        Listing listing = live(user(Role.OWNER, true));
        assertThat(call(HttpMethod.PATCH, "/api/v1/properties/" + listing.id() + "/status",
                Map.of("status", "SOLD", "reason", "SOLD_ON_NIVAS"), listing.owner().token()).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        Map<String, Object> before = jdbc.queryForMap(
                "SELECT status, closed_at, closed_reason FROM properties WHERE id = ?", listing.id());
        takeDown(listing.id());
        takeDown(listing.id()); // a second takedown must not overwrite what the first one recorded

        ResponseEntity<JsonNode> restored = call(HttpMethod.POST, "/api/v1/admin/listings/" + listing.id()
                + "/restore", null, admin);
        assertThat(restored.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(restored.getBody().get("status").asString()).isEqualTo("SOLD");
        assertThat(jdbc.queryForMap("SELECT status, closed_at, closed_reason FROM properties WHERE id = ?",
                listing.id())).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM properties WHERE id = ? AND takedown_reason IS NULL "
                + "AND taken_down_from IS NULL AND taken_down_closed_reason IS NULL", Long.class, listing.id()))
                .isEqualTo(1);
        assertThat(latest(listing.id(), EventTypes.LISTING_CHANGED).get("status").asString()).isEqualTo("SOLD");
        assertThat(http.get().uri("/api/v1/seo/listings/{ref}", listing.ref()).retrieve().toBodilessEntity()
                .getStatusCode()).isEqualTo(HttpStatus.GONE);
    }

    /** B1-W2-9: on the free plan, a listing published after the takedown has taken its place. */
    @Test
    void aRestoreThatWouldExceedThePlanIsRefusedUntilThereIsRoom() {
        User seller = user(Role.OWNER, true);
        Listing first = live(seller);
        takeDown(first.id());
        Map<String, Object> other = new HashMap<>(listingBody());
        other.put("price", 90000); // not a twin of the first
        Listing second = live(seller, other);

        ResponseEntity<JsonNode> refused = call(HttpMethod.POST, "/api/v1/admin/listings/" + first.id()
                + "/restore", null, admin);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(refused.getBody().get("code").asString()).isEqualTo("publish_check_failed");
        assertThat(refused.getBody().get("errors").get(0).get("code").asString()).isEqualTo("plan_limit_reached");
        assertThat(status(first.id())).isEqualTo("ARCHIVED");

        assertThat(call(HttpMethod.PATCH, "/api/v1/properties/" + second.id() + "/status",
                Map.of("status", "ARCHIVED"), seller.token()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(call(HttpMethod.POST, "/api/v1/admin/listings/" + first.id() + "/restore", null, admin)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(status(first.id())).isEqualTo("ACTIVE");
    }

    /**
     * B1-W2-9: a listing hidden by reports keeps its place in the plan, so
     * dismissing the reports can always put it back. If its seller withdraws it
     * meanwhile, dismissing them does not publish it again.
     */
    @Test
    void aHiddenListingKeepsItsPlaceAndStaysWithdrawnIfItsSellerWithdrewIt() {
        User seller = user(Role.OWNER, true);
        Listing hidden = live(seller);
        for (int i = 0; i < 3; i++) {
            report(hidden.id(), user(Role.SEEKER, true), "WRONG_PRICE");
        }
        assertThat(status(hidden.id())).isEqualTo("PENDING_REVIEW");
        Map<String, Object> other = new HashMap<>(listingBody());
        other.put("price", 90000);
        UUID second = UUID.fromString(call(HttpMethod.POST, "/api/v1/properties", other, seller.token())
                .getBody().get("id").asString());
        assertThat(call(HttpMethod.PATCH, "/api/v1/properties/" + second + "/status",
                Map.of("status", "PENDING_REVIEW"), seller.token()).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<JsonNode> full = call(HttpMethod.PATCH, "/api/v1/properties/" + second + "/status",
                Map.of("status", "ACTIVE"), seller.token());
        assertThat(full.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(full.getBody().get("code").asString()).isEqualTo("plan_limit_reached");

        assertThat(call(HttpMethod.PATCH, "/api/v1/properties/" + hidden.id() + "/status",
                Map.of("status", "ARCHIVED"), seller.token()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(call(HttpMethod.POST, "/api/v1/admin/listings/" + hidden.id() + "/reports/dismiss", Map.of(),
                admin).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(status(hidden.id())).isEqualTo("ARCHIVED");
        assertThat(jdbc.queryForObject("SELECT held_for_review_at IS NULL AND closed_at IS NOT NULL FROM properties "
                + "WHERE id = ?", Boolean.class, hidden.id())).isTrue();
        assertThat(call(HttpMethod.PATCH, "/api/v1/properties/" + second + "/status", Map.of("status", "ACTIVE"),
                seller.token()).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private void takeDown(UUID listing) {
        assertThat(call(HttpMethod.POST, "/api/v1/admin/listings/" + listing + "/takedown",
                Map.of("reasonCode", "OTHER", "note", "Checking an appeal"), admin).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    @Test
    void aNewSellersFirstListingGoesLiveAndIntoTheNewSellersQueue() {
        User seller = user(Role.OWNER, false);
        Listing first = live(seller);
        // Live straight away: the queue is a look afterwards, not a gate.
        assertThat(status(first.id())).isEqualTo("ACTIVE");
        // And queued in the same transaction, not eventually.
        JsonNode queued = inQueue("NEW_SELLERS", first.id());
        assertThat(queued).isNotNull();
        assertThat(queued.get("flags").get(0).get("code").asString()).isEqualTo("NEW_SELLER");
        assertThat(queued.get("listing").get("status").asString()).isEqualTo("ACTIVE");
        // Who the new seller is, for the console's seller actions; never their phone or email.
        JsonNode sellerBlock = queued.get("seller");
        assertThat(sellerBlock.get("userId").asString()).isEqualTo(seller.id().toString());
        assertThat(sellerBlock.get("displayName").asString()).isEqualTo("Asha R.");
        assertThat(sellerBlock.get("sellerType").asString()).isEqualTo("OWNER");
        assertThat(sellerBlock.get("firstListedAt").isNull()).isFalse();
        assertThat(sellerBlock.toString()).doesNotContain("@example.test").doesNotContain("98123");

        // Their next listing is not a first listing.
        assertThat(http.patch().uri("/api/v1/properties/{id}/status", first.id())
                .header("Authorization", seller.token()).body(Map.of("status", "ARCHIVED")).retrieve()
                .toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.OK);
        Listing second = live(seller);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM listing_flags WHERE property_id = ?", Long.class,
                second.id())).isZero();

        // Looking at it takes it off the queue.
        Listing another = live(user(Role.AGENT, false));
        assertThat(inQueue("NEW_SELLERS", another.id())).isNotNull();
        assertThat(call(HttpMethod.POST, "/api/v1/admin/listings/" + another.id() + "/acknowledge", null, admin)
                .getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(inQueue("NEW_SELLERS", another.id())).isNull();
        assertThat(status(another.id())).isEqualTo("ACTIVE");
    }

    @Test
    void anUnacknowledgedReportBecomesOverdueAndAcknowledgingClearsIt() {
        Listing listing = live(user(Role.OWNER, true));
        report(listing.id(), null, "OTHER");
        Instant reported = jdbc.queryForObject("SELECT created_at FROM listing_reports WHERE property_id = ?",
                Instant.class, listing.id());

        await().atMost(TIMEOUT).pollInterval(Duration.ofMillis(250))
                .until(() -> inQueue("REPORTS", listing.id()).get("overdue").asBoolean());
        JsonNode item = inQueue("REPORTS", listing.id());
        assertThat(item.get("acknowledgedAt").isNull()).isTrue();
        assertThat(Instant.parse(item.get("dueBy").get("ack24h").asString())).isEqualTo(reported.plusSeconds(1));
        assertThat(Instant.parse(item.get("dueBy").get("resolve15d").asString()))
                .isEqualTo(reported.plus(Duration.ofDays(15)));

        assertThat(call(HttpMethod.POST, "/api/v1/admin/listings/" + listing.id() + "/acknowledge", null, admin)
                .getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        item = inQueue("REPORTS", listing.id());
        // Still in the queue until decided, but no longer overdue.
        assertThat(item).isNotNull();
        assertThat(item.get("overdue").asBoolean()).isFalse();
        assertThat(item.get("acknowledgedAt").isNull()).isFalse();
        JsonNode audit = call(HttpMethod.GET, "/api/v1/admin/moderation/audit?listingId=" + listing.id(), null,
                admin).getBody();
        assertThat(audit.get(0).get("action").asString()).isEqualTo("ACKNOWLEDGE");
    }

    @Test
    void badRequestsAreRefused() {
        Listing listing = live(user(Role.OWNER, true));
        String takedown = "/api/v1/admin/listings/" + listing.id() + "/takedown";
        assertThat(call(HttpMethod.POST, takedown, Map.of(), admin).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(call(HttpMethod.POST, takedown, Map.of("reasonCode", "NOT_A_REASON"), admin).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(call(HttpMethod.POST, takedown, Map.of("reasonCode", "OTHER", "note", "x".repeat(1001)), admin)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(call(HttpMethod.POST, "/api/v1/admin/listings/" + UUID.randomUUID() + "/takedown",
                Map.of("reasonCode", "OTHER"), admin).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(call(HttpMethod.GET, "/api/v1/admin/moderation/queue", null, admin).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(call(HttpMethod.GET, "/api/v1/admin/moderation/queue?type=NOPE", null, admin).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(call(HttpMethod.GET, "/api/v1/admin/moderation/queue?type=REPORTS&size=101", null, admin)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(call(HttpMethod.GET, "/api/v1/admin/moderation/audit", null, admin).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(call(HttpMethod.POST, "/api/v1/admin/listings/" + listing.id() + "/restore", null, admin)
                .getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(status(listing.id())).isEqualTo("ACTIVE");
        JsonNode empty = call(HttpMethod.GET, "/api/v1/admin/moderation/queue?type=AUTO_FLAGGED", null, admin)
                .getBody();
        assertThat(empty.get("content").isArray()).isTrue();
    }

    // -- helpers -------------------------------------------------------------

    record User(UUID id, String token) {
    }

    record Listing(UUID id, String ref, User owner) {
    }

    ResponseEntity<JsonNode> call(HttpMethod method, String uri, Object body, String token) {
        var request = http.method(method).uri(uri);
        if (token != null) {
            request = request.header("Authorization", token);
        }
        if (body != null) {
            request = request.body(body);
        }
        return request.retrieve().toEntity(JsonNode.class);
    }

    /** The listing's item in a queue, paging through it, or null when it is not there. */
    JsonNode inQueue(String type, UUID listingId) {
        for (int page = 0;; page++) {
            JsonNode body = call(HttpMethod.GET, "/api/v1/admin/moderation/queue?type=" + type + "&size=100&page="
                    + page, null, admin).getBody();
            for (JsonNode item : body.get("content")) {
                if (item.get("listing").get("id").asString().equals(listingId.toString())) {
                    return item;
                }
            }
            if (!body.get("hasNext").asBoolean()) {
                return null;
            }
        }
    }

    User user(Role role, boolean phoneVerified) {
        UUID id = UUID.randomUUID();
        replicate(Topics.USER, EventTypes.USER_UPDATED, id, new UserChanged(id, id + "@example.test", "Asha Rao",
                phoneVerified ? "+919812345678" : null, phoneVerified, role, true));
        await().atMost(TIMEOUT).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM seller_profiles WHERE user_id = ?", Long.class, id) == 1);
        return new User(id, TestTokens.bearer(TestTokens.user(id, role)));
    }

    Listing live(User owner) {
        return live(owner, listingBody());
    }

    Listing live(User owner, Map<String, Object> body) {
        JsonNode created = http.post().uri("/api/v1/properties").header("Authorization", owner.token())
                .body(body).retrieve().body(JsonNode.class);
        UUID id = UUID.fromString(created.get("id").asString());
        for (String status : List.of("PENDING_REVIEW", "ACTIVE")) {
            var response = http.patch().uri("/api/v1/properties/{id}/status", id)
                    .header("Authorization", owner.token()).body(Map.of("status", status)).retrieve()
                    .toEntity(String.class);
            assertThat(response.getStatusCode()).as("%s: %s", status, response.getBody()).isEqualTo(HttpStatus.OK);
        }
        return new Listing(id, created.get("ref").asString(), owner);
    }

    void report(UUID listingId, User reporter, String reason) {
        int n = IPS.getAndIncrement();
        var request = http.post().uri("/api/v1/properties/{id}/reports", listingId)
                .header("X-Forwarded-For", "10." + (n >> 16 & 255) + "." + (n >> 8 & 255) + "." + (n & 255));
        if (reporter != null) {
            request = request.header("Authorization", reporter.token());
        }
        assertThat(request.body(Map.of("reason", reason, "reporterId", UUID.randomUUID().toString())).retrieve()
                .toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
    }

    String status(UUID id) {
        return jdbc.queryForObject("SELECT status FROM properties WHERE id = ?", String.class, id);
    }

    JsonNode latest(UUID id, String type) {
        List<String> rows = jdbc.queryForList("SELECT payload::text FROM outbox_events "
                + "WHERE aggregate_id = ? AND event_type = ? ORDER BY id DESC LIMIT 1", String.class, id.toString(),
                type);
        assertThat(rows).as("%s for %s", type, id).isNotEmpty();
        return codec.read(rows.getFirst()).payload();
    }

    List<JsonNode> notices(UUID id, String template) {
        List<JsonNode> notices = new ArrayList<>();
        for (String row : jdbc.queryForList("SELECT payload::text FROM outbox_events "
                + "WHERE aggregate_id = ? AND event_type = ? ORDER BY id", String.class, id.toString(),
                EventTypes.NOTIFICATION_REQUESTED)) {
            JsonNode payload = codec.read(row).payload();
            if (payload.get("template").asString().equals(template)) {
                notices.add(payload);
            }
        }
        return notices;
    }

    static Map<String, Object> listingBody() {
        return new HashMap<>(Map.ofEntries(
                Map.entry("title", "Bright 2 BHK near the metro"),
                Map.entry("description", "Sunny flat, quiet street, five minutes from the station."),
                Map.entry("listingType", "RENT"), Map.entry("propertyType", "APARTMENT"),
                Map.entry("price", 40000), Map.entry("bedrooms", 2), Map.entry("bathrooms", 2),
                Map.entry("carpetAreaSqft", 900), Map.entry("city", "Bengaluru"), Map.entry("state", "Karnataka"),
                Map.entry("latitude", 12.97), Map.entry("longitude", 77.59),
                // Each listing its own photo: the same link on two sellers' listings is a flagged copy.
                Map.entry("images", List.of(Map.of("url", "https://cdn.test/" + UUID.randomUUID() + ".jpg")))));
    }

    void replicate(String topic, String type, UUID aggregate, Object payload) {
        var envelope = codec.envelope(type, aggregate.toString(), 1, payload);
        kafka.send(topic, aggregate.toString(), codec.write(envelope)).join();
    }
}
