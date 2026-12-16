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
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.RestClient;

import com.nivas.contracts.events.EntitlementChanged;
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
 * Reporting a listing (§3.13, BE1-11, DEC-15; UAT-211, UAT-212): anyone may
 * report, once a week per person or browser, within rate limits; only three
 * different signed-in reporters with a verified phone hide a listing.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({ Containers.Postgres.class, Containers.Kafka.class, Containers.Redis.class })
@ActiveProfiles("test")
@RequiresDocker
class ReportFlowIT {

    static final Duration TIMEOUT = Duration.ofSeconds(30);
    static final AtomicInteger IPS = new AtomicInteger(1);

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    KafkaTemplate<String, String> kafka;

    @Autowired
    EventCodec codec;

    RestClient http;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { })
                .build();
    }

    @Test
    void aReportIsAcceptedOncePerPersonOrBrowser() {
        Listing listing = live(user(Role.OWNER, true));

        String browser = UUID.randomUUID().toString();
        assertThat(report(listing.id(), null, ip(), Map.of("reason", "FRAUD_ADVANCE_PAYMENT",
                "details", "Asked for a deposit before a visit", "reporterId", browser)).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);
        ResponseEntity<JsonNode> again = report(listing.id(), null, ip(),
                Map.of("reason", "WRONG_PRICE", "reporterId", browser));
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(again.getBody().get("code").asString()).isEqualTo("already_reported");
        assertThat(again.getBody().get("detail").asString()).isEqualTo("You reported this listing already");

        User seeker = user(Role.SEEKER, false);
        assertThat(report(listing.id(), seeker, ip(), Map.of("reason", "OTHER")).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);
        // The same person from another browser is still the same person.
        assertThat(report(listing.id(), seeker, ip(), Map.of("reason", "OTHER", "reporterId",
                UUID.randomUUID().toString())).getBody().get("code").asString()).isEqualTo("already_reported");

        // A week later they may report again.
        jdbc.update("UPDATE listing_reports SET created_at = created_at - interval '8 days' "
                + "WHERE property_id = ? AND reporter_user_id = ?", listing.id(), seeker.id());
        assertThat(report(listing.id(), seeker, ip(), Map.of("reason", "OTHER")).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);

        // Nothing identifying is stored for an anonymous report beyond the browser's random id.
        Map<String, Object> stored = jdbc.queryForMap("SELECT * FROM listing_reports WHERE reporter_key = ?",
                UUID.fromString(browser));
        assertThat(stored.get("reporter_user_id")).isNull();
        assertThat(stored.get("reporter_phone_verified")).isEqualTo(false);
        assertThat(stored.get("status")).isEqualTo("OPEN");
        assertThat(stored.keySet()).noneMatch(column -> column.contains("ip") || column.contains("phone_number"));
    }

    @Test
    void onlyLiveListingsCanBeReportedAndBadBodiesAreRefused() {
        ResponseEntity<JsonNode> unknown = report(UUID.randomUUID(), null, ip(), Map.of("reason", "OTHER"));
        assertThat(unknown.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(unknown.getBody().get("code").asString()).isEqualTo("listing_not_found");
        assertThat(unknown.getBody().get("detail").asString()).isEqualTo("This listing is no longer available");

        User owner = user(Role.OWNER, true);
        JsonNode created = http.post().uri("/api/v1/properties").header("Authorization", owner.token())
                .body(listingBody()).retrieve().body(JsonNode.class);
        UUID draft = UUID.fromString(created.get("id").asString());
        assertThat(report(draft, null, ip(), Map.of("reason", "OTHER")).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);

        Listing listing = live(user(Role.OWNER, true));
        assertThat(report(listing.id(), null, ip(), Map.of("reason", "NOT_A_REASON")).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(report(listing.id(), null, ip(), Map.of()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(report(listing.id(), null, ip(), Map.of("reason", "OTHER", "details", "x".repeat(501)))
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(report(listing.id(), null, ip(), Map.of("reason", "OTHER", "details", "x".repeat(500)))
                .getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
    }

    @Test
    void fivePerHourPerAddress() {
        Listing listing = live(user(Role.OWNER, true));
        String address = ip();
        for (int i = 0; i < 5; i++) {
            assertThat(report(listing.id(), null, address, Map.of("reason", "OTHER")).getStatusCode())
                    .isEqualTo(HttpStatus.ACCEPTED);
        }
        ResponseEntity<JsonNode> limited = report(listing.id(), null, address, Map.of("reason", "OTHER"));
        assertThat(limited.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(limited.getBody().get("code").asString()).isEqualTo("rate_limited");
        assertThat(limited.getBody().get("detail").asString()).isEqualTo("Too many reports");
        assertThat(Long.parseLong(limited.getHeaders().getFirst("Retry-After"))).isBetween(1L, 3600L);
        // Another address is not affected.
        assertThat(report(listing.id(), null, ip(), Map.of("reason", "OTHER")).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);
    }

    @Test
    void twentyPerDayPerUser() {
        // One seller on a bigger plan with 21 live listings.
        User seller = user(Role.AGENT, true);
        replicate(Topics.BILLING, EventTypes.ENTITLEMENT_CHANGED, seller.id(),
                new EntitlementChanged(seller.id(), "PRO", 25, false, Instant.now().plus(Duration.ofDays(30))));
        await().atMost(TIMEOUT).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM seller_entitlements WHERE user_id = ?", Long.class, seller.id()) == 1);
        List<Listing> listings = new ArrayList<>();
        while (listings.size() < 21) {
            listings.add(live(seller));
        }
        User seeker = user(Role.SEEKER, false);
        for (int i = 0; i < 20; i++) {
            assertThat(report(listings.get(i).id(), seeker, ip(), Map.of("reason", "OTHER")).getStatusCode())
                    .as("report %d", i).isEqualTo(HttpStatus.ACCEPTED);
        }
        ResponseEntity<JsonNode> limited = report(listings.get(20).id(), seeker, ip(), Map.of("reason", "OTHER"));
        assertThat(limited.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(limited.getBody().get("code").asString()).isEqualTo("rate_limited");
    }

    @Test
    void anonymousReportsNeverHideAListing() {
        Listing listing = live(user(Role.OWNER, true));
        for (int i = 0; i < 3; i++) {
            assertThat(report(listing.id(), null, ip(), Map.of("reason", "FRAUD_ADVANCE_PAYMENT", "reporterId",
                    UUID.randomUUID().toString())).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        }
        // Signed in without a verified phone counts no more than anonymous.
        for (int i = 0; i < 3; i++) {
            assertThat(report(listing.id(), user(Role.SEEKER, false), ip(), Map.of("reason", "OTHER"))
                    .getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        }
        assertThat(status(listing.id())).isEqualTo("ACTIVE");
        assertThat(http.get().uri("/api/v1/seo/listings/{ref}", listing.ref()).retrieve().toBodilessEntity()
                .getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void twoVerifiedAndOneUnverifiedReporterLeaveItLive() {
        Listing listing = live(user(Role.OWNER, true));
        report(listing.id(), user(Role.SEEKER, true), ip(), Map.of("reason", "FRAUD_ADVANCE_PAYMENT"));
        report(listing.id(), user(Role.SEEKER, true), ip(), Map.of("reason", "FRAUD_ADVANCE_PAYMENT"));
        report(listing.id(), user(Role.SEEKER, false), ip(), Map.of("reason", "FRAUD_ADVANCE_PAYMENT"));
        // The owner reporting their own listing does not count either.
        report(listing.id(), listing.owner(), ip(), Map.of("reason", "OTHER"));
        assertThat(status(listing.id())).isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM listing_reports WHERE property_id = ?", Long.class,
                listing.id())).isEqualTo(4);
    }

    @Test
    void threeVerifiedReportersHideTheListingUntilAModeratorDecides() {
        Listing listing = live(user(Role.OWNER, true));
        // Warm the public detail cache: hiding must not leave a cached copy behind.
        assertThat(http.get().uri("/api/v1/properties/{id}", listing.id()).retrieve().toBodilessEntity()
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        for (int i = 0; i < 3; i++) {
            assertThat(status(listing.id())).isEqualTo("ACTIVE");
            assertThat(report(listing.id(), user(Role.SEEKER, true), ip(),
                    Map.of("reason", "FRAUD_ADVANCE_PAYMENT")).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        }
        assertThat(status(listing.id())).isEqualTo("PENDING_REVIEW");
        assertThat(jdbc.queryForObject("SELECT held_for_review_at IS NOT NULL AND closed_at IS NULL "
                + "FROM properties WHERE id = ?", Boolean.class, listing.id())).isTrue();

        // Gone from public view: 404 (not 410), and search is told through the snapshot.
        ResponseEntity<JsonNode> seo = http.get().uri("/api/v1/seo/listings/{ref}", listing.ref()).retrieve()
                .toEntity(JsonNode.class);
        assertThat(seo.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(http.get().uri("/api/v1/properties/{id}", listing.id()).retrieve().toBodilessEntity()
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        JsonNode snapshot = latest(listing.id(), EventTypes.LISTING_CHANGED);
        assertThat(snapshot.get("status").asString()).isEqualTo("PENDING_REVIEW");

        // The seller is told, once.
        JsonNode notice = latest(listing.id(), EventTypes.NOTIFICATION_REQUESTED);
        assertThat(notice.get("template").asString()).isEqualTo("moderation.report_received");
        assertThat(notice.get("recipientId").asString()).isEqualTo(listing.owner().id().toString());
        assertThat(notice.get("channel").asString()).isEqualTo("IN_APP");
        assertThat(notice.get("params").get("url").asString()).isEqualTo("/dashboard/listings/" + listing.id());
        // (Besides listing.live from the first publish, BE1-19.)
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM outbox_events
                WHERE aggregate_id = ? AND event_type = ? AND payload -> 'payload' ->> 'template' <> 'listing.live'
                """, Long.class, listing.id().toString(), EventTypes.NOTIFICATION_REQUESTED)).isEqualTo(1);

        // Further reports are 404, and the seller cannot simply publish it again.
        assertThat(report(listing.id(), user(Role.SEEKER, true), ip(), Map.of("reason", "OTHER")).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        ResponseEntity<JsonNode> republish = http.patch().uri("/api/v1/properties/{id}/status", listing.id())
                .header("Authorization", listing.owner().token()).body(Map.of("status", "ACTIVE")).retrieve()
                .toEntity(JsonNode.class);
        assertThat(republish.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(status(listing.id())).isEqualTo("PENDING_REVIEW");
    }

    @Test
    void onlyAdminsListReports() {
        Listing listing = live(user(Role.OWNER, true));
        report(listing.id(), null, ip(), Map.of("reason", "WRONG_PRICE", "details", "Price is per day, not month"));

        String admin = TestTokens.bearer(TestTokens.user(UUID.randomUUID(), Role.ADMIN));
        ResponseEntity<JsonNode> page = http.get().uri("/api/v1/admin/listing-reports?status=OPEN&page=0&size=100")
                .header("Authorization", admin).retrieve().toEntity(JsonNode.class);
        assertThat(page.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode body = page.getBody();
        assertThat(body.get("page").asInt()).isZero();
        assertThat(body.get("totalElements").asLong()).isPositive();
        JsonNode mine = null;
        int total = (int) body.get("totalElements").asLong();
        for (int p = 0; mine == null && p * 100 < total; p++) {
            for (JsonNode item : http.get().uri("/api/v1/admin/listing-reports?status=OPEN&page={p}&size=100", p)
                    .header("Authorization", admin).retrieve().body(JsonNode.class).get("content")) {
                assertThat(item.get("status").asString()).isEqualTo("OPEN");
                if (item.get("listingId").asString().equals(listing.id().toString())) {
                    mine = item;
                }
            }
        }
        assertThat(mine).isNotNull();
        assertThat(mine.get("reason").asString()).isEqualTo("WRONG_PRICE");
        assertThat(mine.get("details").asString()).isEqualTo("Price is per day, not month");
        List<String> fields = new ArrayList<>();
        mine.properties().forEach(entry -> fields.add(entry.getKey()));
        assertThat(fields).containsExactlyInAnyOrder("id", "listingId", "reason", "status", "createdAt", "details");

        assertThat(http.get().uri("/api/v1/admin/listing-reports").header("Authorization", listing.owner().token())
                .retrieve().toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(http.get().uri("/api/v1/admin/listing-reports").retrieve().toBodilessEntity().getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(http.get().uri("/api/v1/admin/listing-reports?status=NOPE").header("Authorization", admin)
                .retrieve().toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // -- helpers -------------------------------------------------------------

    record User(UUID id, String token) {
    }

    record Listing(UUID id, String ref, User owner) {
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
        JsonNode created = http.post().uri("/api/v1/properties").header("Authorization", owner.token())
                .body(listingBody()).retrieve().body(JsonNode.class);
        UUID id = UUID.fromString(created.get("id").asString());
        for (String status : List.of("PENDING_REVIEW", "ACTIVE")) {
            var response = http.patch().uri("/api/v1/properties/{id}/status", id)
                    .header("Authorization", owner.token()).body(Map.of("status", status)).retrieve()
                    .toEntity(String.class);
            assertThat(response.getStatusCode()).as("%s: %s", status, response.getBody()).isEqualTo(HttpStatus.OK);
        }
        return new Listing(id, created.get("ref").asString(), owner);
    }

    ResponseEntity<JsonNode> report(UUID listingId, User reporter, String ip, Map<String, Object> body) {
        var request = http.post().uri("/api/v1/properties/{id}/reports", listingId).header("X-Forwarded-For", ip);
        if (reporter != null) {
            request = request.header("Authorization", reporter.token());
        }
        return request.body(body).retrieve().toEntity(JsonNode.class);
    }

    /** A fresh client address per call, so the per-address limit only bites where a test means it to. */
    static String ip() {
        int n = IPS.getAndIncrement();
        return "10." + (n >> 16 & 255) + "." + (n >> 8 & 255) + "." + (n & 255);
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

    static Map<String, Object> listingBody() {
        Map<String, Object> body = new HashMap<>(Map.ofEntries(
                Map.entry("title", "Bright 2 BHK near the metro"),
                Map.entry("description", "Sunny flat, quiet street, five minutes from the station."),
                Map.entry("listingType", "RENT"), Map.entry("propertyType", "APARTMENT"),
                Map.entry("price", 40000), Map.entry("bedrooms", 2), Map.entry("bathrooms", 2),
                Map.entry("carpetAreaSqft", 900), Map.entry("city", "Bengaluru"), Map.entry("state", "Karnataka"),
                Map.entry("latitude", 12.97), Map.entry("longitude", 77.59),
                Map.entry("images", List.of(Map.of("url", "https://cdn.test/1.jpg")))));
        return body;
    }

    void replicate(String topic, String type, UUID aggregate, Object payload) {
        var envelope = codec.envelope(type, aggregate.toString(), 1, payload);
        kafka.send(topic, aggregate.toString(), codec.write(envelope)).join();
    }
}
