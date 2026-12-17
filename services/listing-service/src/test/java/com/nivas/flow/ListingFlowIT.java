package com.nivas.flow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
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
 * listing-service end to end with real Postgres, Kafka and Redis:
 * <ul>
 * <li>an owner creates and publishes a listing, and each change lands in the
 * outbox as a full snapshot at the committed version;</li>
 * <li>the free plan's one-live-listing quota is enforced from the local
 * entitlement replica, and an {@code EntitlementChanged} event lifts it;</li>
 * <li>the owner's name comes from the {@code UserChanged} replica;</li>
 * <li>the internal snapshot walk needs a service token, not a user one.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        // BE1-16: as UAT-223 sets it; the other tests here are rentals or in Karnataka.
        properties = "nivas.listing.rera-required-states=MH")
@Import({ Containers.Postgres.class, Containers.Kafka.class, Containers.Redis.class })
@ActiveProfiles("test")
@RequiresDocker
class ListingFlowIT {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    KafkaTemplate<String, String> kafka;

    @Autowired
    EventCodec codec;

    @Autowired
    com.nivas.catalog.lifecycle.ListingExpiryNotices expiryNotices;

    @Autowired
    com.nivas.catalog.PropertyService propertyService;

    @Autowired
    com.nivas.catalog.PropertyRepository properties;

    @Autowired
    com.nivas.views.ViewCountFlusher flusher;

    @Autowired
    org.springframework.transaction.PlatformTransactionManager transactions;

    RestClient http;
    UUID owner;
    String ownerToken;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { })
                .build();
        owner = UUID.randomUUID();
        ownerToken = TestTokens.bearer(TestTokens.user(owner, Role.OWNER));
    }

    @Test
    void publishUnderQuotaThenUpgrade() {
        replicate(Topics.USER, EventTypes.USER_UPDATED, owner, 1,
                new UserChanged(owner, owner + "@example.test", "Priya Sharma", "+919800000000", true, Role.OWNER,
                        true));

        UUID first = create();
        assertThat(goLive(first).getStatusCode()).isEqualTo(HttpStatus.OK);

        // Snapshots in the outbox carry the committed version, newest last.
        // (Notices to the seller share the aggregate id; BE1-19 sends listing.live on the first publish.)
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT event_type, payload FROM outbox_events WHERE aggregate_id = ? AND event_type <> ? ORDER BY id",
                first.toString(), EventTypes.NOTIFICATION_REQUESTED);
        assertThat(rows).isNotEmpty().allSatisfy(r -> assertThat(r.get("event_type")).isEqualTo("listing.changed"));
        JsonNode latest = codec.read(json(rows.getLast().get("payload"))).payload();
        assertThat(latest.get("status").asString()).isEqualTo("ACTIVE");
        assertThat(latest.get("qualityScore").asInt()).isPositive();

        // The public seller block is rendered from the user replica; the owner block is gone.
        await().atMost(TIMEOUT).untilAsserted(() -> {
            JsonNode detail = http.get().uri("/api/v1/properties/{id}", first).retrieve().body(JsonNode.class);
            assertThat(detail.get("seller").get("displayName").asString()).isEqualTo("Priya S.");
            assertThat(detail.has("owner")).isFalse();
        });

        // Free plan: one live listing. The second publish is refused, with a reason.
        UUID second = create();
        var refused = goLive(second);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        // A stable code and the numbers; never "upgrade" while paid plans may be off (PM-SELLER-01, DEC-112 c).
        JsonNode full = codec.objectMapper().readTree(refused.getBody());
        assertThat(full.get("code").asString()).isEqualTo("plan_limit_reached");
        assertThat(full.get("detail").asString())
                .isEqualTo("Your plan allows 1 live listing and you already have 1. Close one to publish this.");
        assertThat(full.get("plan").asString()).isEqualTo("FREE_LISTING");
        assertThat(full.get("listingsAllowed").asInt()).isEqualTo(1);
        assertThat(full.get("listingsUsed").asInt()).isEqualTo(1);
        assertThat(refused.getBody().toLowerCase()).doesNotContain("upgrade");

        // A purchase in monetization arrives as an event; no call is made back.
        replicate(Topics.BILLING, EventTypes.ENTITLEMENT_CHANGED, owner, 0,
                new EntitlementChanged(owner, "PRO", 5, true, Instant.now().plus(Duration.ofDays(30))));
        await().atMost(TIMEOUT).untilAsserted(() -> {
            var accepted = http.patch().uri("/api/v1/properties/{id}/status", second)
                    .header("Authorization", ownerToken)
                    .body(Map.of("status", "ACTIVE")).retrieve().toEntity(JsonNode.class);
            assertThat(accepted.getStatusCode()).isEqualTo(HttpStatus.OK);
            // A paid plan no longer brings a verified badge (DEC-05, BE1-09).
            assertThat(accepted.getBody().get("verified").asBoolean()).isFalse();
        });
        assertThat(jdbc.queryForObject("SELECT verified FROM properties WHERE id = ?", Boolean.class, second))
                .isFalse();
        assertThat(latestSnapshot(second).get("verified").asBoolean()).isFalse();

        // Only an admin sets it, by hand.
        assertThat(http.post().uri("/api/v1/properties/{id}/verify", second).header("Authorization", ownerToken)
                .retrieve().toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        String adminToken = TestTokens.bearer(TestTokens.user(UUID.randomUUID(), Role.ADMIN));
        var verified = http.post().uri("/api/v1/properties/{id}/verify", second).header("Authorization", adminToken)
                .retrieve().toEntity(JsonNode.class);
        assertThat(verified.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(verified.getBody().get("verified").asBoolean()).isTrue();
        assertThat(latestSnapshot(second).get("verified").asBoolean()).isTrue();
    }

    @Test
    void internalSnapshotWalkNeedsAServiceToken() {
        UUID id = create();
        var live = goLive(id);
        assertThat(live.getStatusCode()).as("go live: %s", live.getBody()).isEqualTo(HttpStatus.OK);

        // Publishing a live listing again would be a refresh that skips the cooldown.
        var republish = http.patch().uri("/api/v1/properties/{id}/status", id).header("Authorization", ownerToken)
                .body(Map.of("status", "ACTIVE")).retrieve().toEntity(String.class);
        assertThat(republish.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        // And the refresh cooldown starts at publish, with a readable wait.
        var refresh = http.post().uri("/api/v1/properties/{id}/refresh", id).header("Authorization", ownerToken)
                .retrieve().toEntity(String.class);
        assertThat(refresh.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(refresh.getBody()).contains("again in 24 hours");

        var asUser = http.get().uri("/internal/listings/{id}", id).header("Authorization", ownerToken)
                .retrieve().toBodilessEntity();
        assertThat(asUser.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        String service = TestTokens.bearer(TestTokens.service("search-service"));
        JsonNode page = http.get().uri("/internal/listings/snapshots?limit=500").header("Authorization", service)
                .retrieve().body(JsonNode.class);
        assertThat(page.get("items").valueStream().map(n -> n.get("id").asString()))
                .contains(id.toString());

        // Every live listing is reached, whatever its id: Postgres orders UUIDs
        // as unsigned bytes, so a walk must start below 00000000-…, not at
        // Java's signed minimum (which Postgres puts in the middle).
        UUID low = UUID.fromString("00000000-0000-4000-8000-" + id.toString().substring(24));
        // Children first: their foreign keys cascade on delete, not on update.
        for (String child : List.of("property_amenities", "property_images", "property_price_changes",
                "listing_flags")) {
            jdbc.update("DELETE FROM " + child + " WHERE property_id = ?", id);
        }
        jdbc.update("UPDATE properties SET id = ? WHERE id = ?", low, id);
        JsonNode again = http.get().uri("/internal/listings/snapshots?limit=500").header("Authorization", service)
                .retrieve().body(JsonNode.class);
        assertThat(again.get("items").valueStream().map(n -> n.get("id").asString()))
                .contains(low.toString());
    }

    /**
     * B1-W1-4: the launch job re-emits every listing's current snapshot with a
     * newer version, so replicas that ignore stale versions take it, and SQL-only
     * changes (the V7_1 backfill, the V8 badge reset) reach them.
     */
    @Test
    void adminCanRepublishEverySnapshot() {
        UUID id = create();
        long before = jdbc.queryForObject("SELECT version FROM properties WHERE id = ?", Long.class, id);
        java.sql.Timestamp updatedBefore = jdbc.queryForObject("SELECT updated_at FROM properties WHERE id = ?",
                java.sql.Timestamp.class, id);
        // A change made in SQL alone, like the backfill's, emits nothing by itself.
        jdbc.update("UPDATE properties SET title = 'Renamed in SQL only' WHERE id = ?", id);

        String adminToken = TestTokens.bearer(TestTokens.user(UUID.randomUUID(), Role.ADMIN));
        var response = http.post().uri("/api/v1/admin/listings/snapshots/republish")
                .header("Authorization", adminToken).retrieve().toEntity(JsonNode.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        long total = jdbc.queryForObject("SELECT count(*) FROM properties", Long.class);
        assertThat(response.getBody().get("republished").asLong()).isEqualTo(total);

        assertThat(jdbc.queryForObject("SELECT version FROM properties WHERE id = ?", Long.class, id))
                .isEqualTo(before + 1);
        assertThat(jdbc.queryForObject("SELECT updated_at FROM properties WHERE id = ?", java.sql.Timestamp.class,
                id)).isEqualTo(updatedBefore);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT payload FROM outbox_events WHERE aggregate_id = ? ORDER BY id", id.toString());
        var envelope = codec.read(json(rows.getLast().get("payload")));
        assertThat(envelope.aggregateVersion()).isEqualTo(before + 1);
        assertThat(envelope.payload().get("title").asString()).isEqualTo("Renamed in SQL only");

        assertThat(http.post().uri("/api/v1/admin/listings/snapshots/republish").header("Authorization", ownerToken)
                .retrieve().toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(http.post().uri("/api/v1/admin/listings/snapshots/republish").retrieve().toBodilessEntity()
                .getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void draftsAreNotPublic() {
        UUID id = create();
        assertThat(http.get().uri("/api/v1/properties/{id}", id).retrieve().toBodilessEntity().getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(http.get().uri("/api/v1/properties/{id}/manage", id).header("Authorization", ownerToken)
                .retrieve().toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    /**
     * PM-11 and BE1-19 (UAT-226 API): the seller hears when the listing goes live, once three days before it
     * expires and once when it has, in the app and by email. The admin trigger runs the job now.
     */
    @Test
    void sellersAreToldWhenAListingGoesLiveIsExpiringAndHasExpired() {
        UUID id = create();
        assertThat(goLive(id).getStatusCode()).isEqualTo(HttpStatus.OK);
        String ref = jdbc.queryForObject("SELECT public_ref FROM properties WHERE id = ?", String.class, id);
        UUID other = UUID.randomUUID();
        String admin = TestTokens.bearer(TestTokens.user(UUID.randomUUID(), Role.ADMIN));

        List<JsonNode> live = notifications(id, "listing.live");
        assertThat(live).extracting(n -> n.get("channel").asString()).containsExactlyInAnyOrder("IN_APP", "EMAIL");
        assertThat(live).extracting(n -> n.get("dedupeKey").asString()).doesNotHaveDuplicates();
        assertThat(live.getFirst().get("recipientId").asString()).isEqualTo(owner.toString());
        assertThat(live.getFirst().get("params").get("ref").asString()).isEqualTo(ref);
        assertThat(live.getFirst().get("params").get("listingUrl").asString()).startsWith("/properties/")
                .endsWith("-" + ref);
        // Back to draft and live again is not news.
        http.patch().uri("/api/v1/properties/{id}/status", id).header("Authorization", ownerToken)
                .body(Map.of("status", "DRAFT")).retrieve().toBodilessEntity();
        assertThat(goLive(id).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(notifications(id, "listing.live")).hasSize(2);

        // Not yet due: still more than three days to go.
        jdbc.update("UPDATE properties SET expires_at = now() + interval '10 days' WHERE id = ?", id);
        assertThat(runExpiryJob(admin).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(notifications(id, "listing.expiring")).isEmpty();

        jdbc.update("UPDATE properties SET expires_at = now() + interval '2 days' WHERE id = ?", id);
        runExpiryJob(admin);
        runExpiryJob(admin);
        expiryNotices.remindExpiring();
        List<JsonNode> expiring = notifications(id, "listing.expiring");
        assertThat(expiring).extracting(n -> n.get("channel").asString())
                .containsExactlyInAnyOrder("IN_APP", "EMAIL");
        assertThat(expiring).allSatisfy(n -> {
            assertThat(n.get("recipientId").asString()).isEqualTo(owner.toString());
            assertThat(n.get("params").get("url").asString())
                    .isEqualTo("/dashboard/listings/" + id + "?action=refresh");
            assertThat(n.get("params").get("ref").asString()).isEqualTo(ref);
            assertThat(n.get("params").get("listingTitle").asString()).isEqualTo("Bright 2 BHK near the metro");
            assertThat(n.get("params").get("expiresOn").asString()).isNotBlank();
        });

        jdbc.update("UPDATE properties SET expires_at = now() - interval '1 minute' WHERE id = ?", id);
        var run = runExpiryJob(admin);
        assertThat(run.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(run.getBody().get("expired").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM properties WHERE id = ?", String.class, id))
                .isEqualTo("EXPIRED");
        assertThat(propertyService.expire(id)).isFalse();
        List<JsonNode> expired = notifications(id, "listing.expired");
        assertThat(expired).extracting(n -> n.get("channel").asString())
                .containsExactlyInAnyOrder("IN_APP", "EMAIL");
        assertThat(expired).allSatisfy(n -> assertThat(n.get("params").get("url").asString())
                .isEqualTo("/dashboard/listings/" + id));
        assertThat(notifications(other, "listing.expiring")).isEmpty();

        // Reposting an expired listing is not a first publish either.
        http.post().uri("/api/v1/properties/{id}/repost", id).header("Authorization", ownerToken).retrieve()
                .toBodilessEntity();
        assertThat(notifications(id, "listing.live")).hasSize(2);

        // Admins only.
        assertThat(runExpiryJob(ownerToken).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    private org.springframework.http.ResponseEntity<JsonNode> runExpiryJob(String token) {
        return http.post().uri("/api/v1/admin/listings/jobs/expiry/run").header("Authorization", token).retrieve()
                .toEntity(JsonNode.class);
    }

    private List<JsonNode> notifications(UUID listing, String template) {
        return jdbc.queryForList("""
                SELECT payload FROM outbox_events
                WHERE topic = 'nivas.notification.v1' AND aggregate_id = ? ORDER BY id
                """, Object.class, listing.toString()).stream()
                .map(row -> codec.read(json(row)).payload())
                .filter(payload -> template.equals(payload.get("template").asString()))
                .toList();
    }

    /** PM-7: an incomplete draft cannot be submitted for review, and one answer lists everything missing. */
    @Test
    void submittingAnIncompleteDraftListsEverythingMissing() {
        Map<String, Object> body = listingBody(List.of());
        body.remove("latitude");
        body.remove("longitude");
        body.remove("bedrooms");
        JsonNode created = http.post().uri("/api/v1/properties").header("Authorization", ownerToken).body(body)
                .retrieve().body(JsonNode.class);
        UUID id = UUID.fromString(created.get("id").asString());

        var refused = http.patch().uri("/api/v1/properties/{id}/status", id).header("Authorization", ownerToken)
                .body(Map.of("status", "PENDING_REVIEW")).retrieve().toEntity(JsonNode.class);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(refused.getBody().get("code").asString()).isEqualTo("validation_failed");
        assertThat(refused.getBody().get("errors").valueStream().map(e -> e.get("field").asString()))
                .containsExactlyInAnyOrder("latitude", "longitude", "images", "bedrooms");
        assertThat(refused.getBody().get("detail").asString())
                .contains("coordinates").contains("photo").contains("bedroom");
        assertThat(jdbc.queryForObject("SELECT status FROM properties WHERE id = ?", String.class, id))
                .isEqualTo("DRAFT");
    }

    /** PM-21: coordinates must be in the listing's city when the city's localities are known. */
    @Test
    void coordinatesFarFromTheCityAreRefused() {
        JsonNode created = http.post().uri("/api/v1/properties").header("Authorization", ownerToken)
                .body(listingBody(List.of("https://cdn.test/1.jpg"), Map.of("city", "Mumbai", "state", "Maharashtra")))
                .retrieve().body(JsonNode.class);
        UUID id = UUID.fromString(created.get("id").asString());

        var refused = http.patch().uri("/api/v1/properties/{id}/status", id).header("Authorization", ownerToken)
                .body(Map.of("status", "PENDING_REVIEW")).retrieve().toEntity(JsonNode.class);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(refused.getBody().get("detail").asString()).contains("Mumbai");

        // Bengaluru coordinates in Bengaluru, as everywhere else in this test, are fine.
        assertThat(goLive(create()).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    /** API-17: a price too large for the column is a validation error, not a conflict. */
    @Test
    void oversizedAmountsAreValidationErrors() {
        for (Map.Entry<String, Object> bad : List.<Map.Entry<String, Object>>of(
                Map.entry("price", 1e30), Map.entry("securityDeposit", new java.math.BigDecimal("1000000000000")),
                Map.entry("maintenanceMonthly", new java.math.BigDecimal("10000000000")),
                Map.entry("price", new java.math.BigDecimal("40000.123")))) {
            var refused = http.post().uri("/api/v1/properties").header("Authorization", ownerToken)
                    .body(listingBody(List.of(), Map.of(bad.getKey(), bad.getValue())))
                    .retrieve().toEntity(JsonNode.class);
            assertThat(refused.getStatusCode()).as(bad.toString()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(refused.getBody().get("errors").valueStream().map(e -> e.get("field").asString()))
                    .as(bad.toString()).containsExactly(bad.getKey());
        }
    }

    /** API-18: unsafe image links and impossible details are refused on create and update. */
    @Test
    void implausibleListingDetailsAreRefused() {
        List<Map.Entry<Map<String, Object>, String>> cases = List.of(
                Map.entry(Map.of("images", List.of(Map.of("url", "javascript:alert(1)"))), "images[0].url"),
                Map.entry(Map.of("images", List.of(Map.of("url", "data:text/html,hi"))), "images[0].url"),
                Map.entry(Map.of("pincode", "abcdef"), "pincode"),
                Map.entry(Map.of("pincode", "5600"), "pincode"),
                Map.entry(Map.of("floorNumber", -5), "floorNumber"),
                Map.entry(Map.of("totalFloors", 0), "totalFloors"),
                Map.entry(Map.of("builtUpAreaSqft", 100, "carpetAreaSqft", 2000), "builtUpAreaSqft"),
                // Wave-2 privacy gate (DEC-82/82a): a RERA id is a registration number, never free text.
                Map.entry(Map.of("reraId", "call 9876543210"), "reraId"),
                Map.entry(Map.of("reraId", "PRM/KA/RERA/9876543210"), "reraId"),
                Map.entry(Map.of("reraId", "RERA 1 98765 43210"), "reraId"),
                Map.entry(Map.of("reraId", "RERA 98765  43210"), "reraId"),
                Map.entry(Map.of("reraId", "rera@seller.in"), "reraId"),
                Map.entry(Map.of("reraId", "123456789"), "reraId"),
                Map.entry(Map.of("reraId", "letters only"), "reraId"),
                Map.entry(Map.of("reraId", "P51"), "reraId"),
                // ...and a pasted photo link carries no seller-chosen query or fragment.
                Map.entry(Map.of("images", List.of(Map.of("url", "https://cdn.test/1.jpg?c=9876543210"))),
                        "images[0].url"),
                Map.entry(Map.of("images", List.of(Map.of("url", "https://cdn.test/1.jpg#a@b.in"))),
                        "images[0].url"));
        UUID existing = create();
        for (var c : cases) {
            var created = http.post().uri("/api/v1/properties").header("Authorization", ownerToken)
                    .body(listingBody(List.of(), c.getKey())).retrieve().toEntity(JsonNode.class);
            var updated = http.put().uri("/api/v1/properties/{id}", existing).header("Authorization", ownerToken)
                    .body(listingBody(List.of(), c.getKey())).retrieve().toEntity(JsonNode.class);
            for (var response : List.of(created, updated)) {
                assertThat(response.getStatusCode()).as(c.toString()).isEqualTo(HttpStatus.BAD_REQUEST);
                assertThat(response.getBody().get("errors").valueStream().map(e -> e.get("field").asString()))
                        .as(c.toString()).contains(c.getValue());
            }
        }
        // Plausible values still go through: a basement floor, a PIN code, equal areas, real RERA numbers.
        var fine = http.post().uri("/api/v1/properties").header("Authorization", ownerToken)
                .body(listingBody(List.of("HTTPS://cdn.test/a.jpg"), Map.of("floorNumber", -1, "totalFloors", 4,
                        "pincode", "560095", "builtUpAreaSqft", 900, "carpetAreaSqft", 900,
                        "reraId", "PRM/KA/RERA/1251/309/PR/180209/001539")))
                .retrieve().toEntity(JsonNode.class);
        assertThat(fine.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(fine.getBody().get("reraId").asString()).isEqualTo("PRM/KA/RERA/1251/309/PR/180209/001539");
        var refusedRera = http.post().uri("/api/v1/properties").header("Authorization", ownerToken)
                .body(listingBody(List.of(), Map.of("reraId", "RERA 98765 43210"))).retrieve().toEntity(JsonNode.class);
        assertThat(refusedRera.getBody().get("code").asString()).isEqualTo("invalid_parameter");
        assertThat(refusedRera.getBody().get("errors").get(0).get("code").asString()).isEqualTo("invalid_parameter");
        for (String rera : List.of("P51800012345", "PRM/KA/RERA/1251/309/PR/171014/000287", "UPRERAPRJ12345",
                "RAJ-P-2019-1234")) {
            assertThat(put(existing, Map.of("reraId", rera)).get("reraId").asString()).isEqualTo(rera);
        }
        // An empty RERA field means none.
        assertThat(put(existing, Map.of("reraId", "")).get("reraId").isNull()).isTrue();
        var withQuery = http.post().uri("/api/v1/properties").header("Authorization", ownerToken)
                .body(listingBody(List.of("https://cdn.test/1.jpg?w=1600"))).retrieve().toEntity(JsonNode.class);
        assertThat(withQuery.getBody().get("errors").get(0).get("code").asString()).isEqualTo("image_url_has_query");
    }

    /**
     * Wave-2 privacy gate: a pasted link stored before the query rule keeps its
     * photo but loses the seller-chosen query, on the next save and in the
     * republish job, and the snapshot carries the clean link.
     */
    @Test
    void storedPhotoLinksLoseTheirQuery() {
        UUID saved = create();
        UUID untouched = create();
        jdbc.update("UPDATE property_images SET url = 'https://cdn.test/1.jpg?c=9876543210#me@x.in' "
                + "WHERE property_id IN (?, ?)", saved, untouched);

        JsonNode resaved = put(saved, Map.of("images",
                List.of(Map.of("url", "https://cdn.test/1.jpg?c=9876543210#me@x.in"))));
        assertThat(resaved.get("images").get(0).get("url").asString()).isEqualTo("https://cdn.test/1.jpg");

        String adminToken = TestTokens.bearer(TestTokens.user(UUID.randomUUID(), Role.ADMIN));
        assertThat(http.post().uri("/api/v1/admin/listings/snapshots/republish").header("Authorization", adminToken)
                .retrieve().toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(jdbc.queryForList("SELECT url FROM property_images WHERE property_id IN (?, ?)", String.class,
                saved, untouched)).containsOnly("https://cdn.test/1.jpg");
        assertThat(latestSnapshot(untouched).toString()).doesNotContain("9876543210").doesNotContain("me@x.in");
    }

    /** BE1-10 (UAT-044): a seller's list pages in a total order and refuses what it cannot serve. */
    @Test
    void myListingsPageInAStableOrder() {
        List<UUID> ids = new java.util.ArrayList<>();
        for (int i = 0; i < 25; i++) {
            ids.add(create());
        }
        // Saved in the same instant: only the id can tell them apart.
        jdbc.update("UPDATE properties SET updated_at = TIMESTAMPTZ '2026-12-01 10:00:00+00' WHERE owner_id = ?",
                owner);

        List<String> seen = new java.util.ArrayList<>();
        for (int page = 0; page < 4; page++) {
            var response = http.get().uri("/api/v1/properties/mine?size=7&page={page}", page)
                    .header("Authorization", ownerToken).retrieve().toEntity(JsonNode.class);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getHeaders().getCacheControl()).isEqualTo("private, no-store");
            response.getBody().get("content").valueStream().forEach(item -> seen.add(item.get("id").asString()));
        }
        assertThat(seen).hasSize(25).doesNotHaveDuplicates()
                .containsExactlyInAnyOrderElementsOf(ids.stream().map(UUID::toString).toList());
        // Equal updatedAt, so the default order falls to id descending.
        assertThat(seen).containsExactlyElementsOf(jdbc.queryForList(
                "SELECT id::text FROM properties WHERE owner_id = ? ORDER BY updated_at DESC, id DESC", String.class,
                owner));

        JsonNode ascending = http.get().uri("/api/v1/properties/mine?size=100&sort=updatedAt,desc&sort=id,asc")
                .header("Authorization", ownerToken).retrieve().body(JsonNode.class);
        List<String> ascendingIds = ascending.get("content").valueStream().map(n -> n.get("id").asString()).toList();
        assertThat(ascendingIds).containsExactlyElementsOf(seen.reversed());

        for (String query : List.of("size=1000", "size=101", "sort=ownerId", "sort=price&sort=title,desc")) {
            var refused = http.get().uri("/api/v1/properties/mine?" + query).header("Authorization", ownerToken)
                    .retrieve().toEntity(JsonNode.class);
            assertThat(refused.getStatusCode()).as(query).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(refused.getBody().get("code").asString()).as(query).isEqualTo("invalid_parameter");
        }
        for (String sort : List.of("price,asc", "publishedAt,desc", "status", "id,asc")) {
            assertThat(http.get().uri("/api/v1/properties/mine?sort=" + sort).header("Authorization", ownerToken)
                    .retrieve().toBodilessEntity().getStatusCode()).as(sort).isEqualTo(HttpStatus.OK);
        }
    }

    /**
     * Review B1-W2-3 (BE1-19, UAT-052): when a seller's account is deactivated
     * or deleted, every open listing of theirs is archived: search gets an
     * ARCHIVED snapshot, the SEO detail answers 410, drafts go too.
     */
    @Test
    void aDisabledSellersListingsAreArchived() {
        UUID live = create();
        assertThat(goLive(live).getStatusCode()).isEqualTo(HttpStatus.OK);
        UUID draft = create();
        String ref = jdbc.queryForObject("SELECT public_ref FROM properties WHERE id = ?", String.class, live);

        replicate(Topics.USER, EventTypes.USER_UPDATED, owner, 5,
                new UserChanged(owner, null, "Deleted user", null, false, Role.OWNER, false, false, null, null,
                        null));
        await().atMost(TIMEOUT).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM properties WHERE owner_id = ? AND status = 'ARCHIVED' "
                        + "AND closed_at IS NOT NULL", Long.class, owner) == 2);

        assertThat(latestSnapshot(live).get("status").asString()).isEqualTo("ARCHIVED");
        assertThat(http.get().uri("/api/v1/seo/listings/{ref}", ref).retrieve().toBodilessEntity().getStatusCode())
                .isEqualTo(HttpStatus.GONE);
        assertThat(http.get().uri("/api/v1/properties/{id}", live).retrieve().toBodilessEntity().getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(jdbc.queryForObject("SELECT status FROM properties WHERE id = ?", String.class, draft))
                .isEqualTo("ARCHIVED");
        // A later update of the same disabled account archives nothing twice and fails nothing.
        replicate(Topics.USER, EventTypes.USER_UPDATED, owner, 6,
                new UserChanged(owner, null, "Deleted user", null, false, Role.OWNER, false, false, null, null,
                        null));
    }

    /** API-2: concurrent publishes must not take a seller past their plan's limit. */
    @Test
    void concurrentPublishesRespectTheQuota() throws Exception {
        List<UUID> drafts = new java.util.ArrayList<>();
        for (int i = 0; i < 6; i++) {
            UUID id = create();
            http.patch().uri("/api/v1/properties/{id}/status", id).header("Authorization", ownerToken)
                    .body(Map.of("status", "PENDING_REVIEW")).retrieve().toBodilessEntity();
            drafts.add(id);
        }
        var start = new java.util.concurrent.CountDownLatch(1);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(drafts.size())) {
            List<java.util.concurrent.Future<HttpStatusCode>> results = drafts.stream()
                    .map(id -> pool.submit(() -> {
                        start.await();
                        return http.patch().uri("/api/v1/properties/{id}/status", id)
                                .header("Authorization", ownerToken).body(Map.of("status", "ACTIVE"))
                                .retrieve().toBodilessEntity().getStatusCode();
                    }))
                    .toList();
            start.countDown();
            List<HttpStatusCode> statuses = new java.util.ArrayList<>();
            for (var result : results) {
                statuses.add(result.get());
            }
            assertThat(statuses).filteredOn(s -> s.value() == 200).hasSize(1);
            assertThat(statuses).filteredOn(s -> s.value() == 409).hasSize(5);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM properties WHERE owner_id = ? AND status = 'ACTIVE'",
                Long.class, owner)).isEqualTo(1L);
    }

    /** API-1: replacing photos on a listing that already has some used to fail with 409. */
    @Test
    void photosCanBeReplacedRepeatedly() {
        UUID id = create();
        for (List<String> urls : List.of(
                List.of("https://cdn.test/1.jpg", "https://cdn.test/2.jpg"),
                List.of("https://cdn.test/1.jpg", "https://cdn.test/2.jpg"),
                List.of("https://cdn.test/3.jpg", "https://cdn.test/1.jpg", "https://cdn.test/2.jpg"),
                List.of("https://cdn.test/2.jpg"))) {
            var updated = http.put().uri("/api/v1/properties/{id}", id).header("Authorization", ownerToken)
                    .body(listingBody(urls)).retrieve().toEntity(JsonNode.class);
            assertThat(updated.getStatusCode()).as("PUT %s: %s", urls, updated.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(updated.getBody().get("images").valueStream().map(n -> n.get("url").asString()))
                    .containsExactlyElementsOf(urls);
        }
        JsonNode persisted = http.get().uri("/api/v1/properties/{id}/manage", id).header("Authorization", ownerToken)
                .retrieve().body(JsonNode.class);
        assertThat(persisted.get("images").valueStream().map(n -> n.get("url").asString()))
                .containsExactly("https://cdn.test/2.jpg");
    }

    @Test
    void refSlugAndCanonicalCity() {
        // Any spelling of a registry city is stored canonically.
        JsonNode created = http.post().uri("/api/v1/properties").header("Authorization", ownerToken)
                .body(listingBody(List.of("https://cdn.test/1.jpg"), Map.of("city", "bengaluru", "state", "Kerala")))
                .retrieve().body(JsonNode.class);
        UUID id = UUID.fromString(created.get("id").asString());
        String ref = created.get("ref").asString();
        assertThat(ref).matches("^[0-9abcdefghjkmnpqrstvwxyz]{8}$");
        assertThat(created.get("city").asString()).isEqualTo("Bengaluru");
        assertThat(created.get("state").asString()).isEqualTo("Karnataka");
        assertThat(created.get("slug").asString()).isEqualTo("2-bhk-apartment-for-rent-in-bengaluru");
        assertThat(created.get("citySlug").asString()).isEqualTo("bengaluru");
        assertThat(created.get("localityUrlSlug").isNull()).isTrue();

        // A city outside the registry is refused, with a code on the field.
        var unknown = http.post().uri("/api/v1/properties").header("Authorization", ownerToken)
                .body(listingBody(List.of("https://cdn.test/1.jpg"), Map.of("city", "qatown18588")))
                .retrieve().toEntity(JsonNode.class);
        assertThat(unknown.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(unknown.getBody().get("code").asString()).isEqualTo("validation_failed");
        assertThat(unknown.getBody().get("errors").get(0).get("field").asString()).isEqualTo("city");
        assertThat(unknown.getBody().get("errors").get(0).get("code").asString()).isEqualTo("unknown_city");

        // Title and price edits keep the slug and the ref.
        JsonNode edited = put(id, Map.of("title", "A sunnier title for the same flat", "price", 45000));
        assertThat(edited.get("slug").asString()).isEqualTo("2-bhk-apartment-for-rent-in-bengaluru");
        assertThat(edited.get("ref").asString()).isEqualTo(ref);

        // Locality and BHK changes move the slug, never the ref.
        UUID koramangala = jdbc.queryForObject("SELECT id FROM localities WHERE slug = 'bengaluru-koramangala'",
                UUID.class);
        JsonNode moved = put(id, Map.of("localityId", koramangala, "bedrooms", 3));
        assertThat(moved.get("slug").asString()).isEqualTo("3-bhk-apartment-for-rent-in-koramangala-bengaluru");
        assertThat(moved.get("localityUrlSlug").asString()).isEqualTo("koramangala");
        assertThat(moved.get("locality").get("urlSlug").asString()).isEqualTo("koramangala");
        assertThat(moved.get("ref").asString()).isEqualTo(ref);

        // A locality from another city is refused, on create and on update (B1-W1-3).
        UUID elsewhere = jdbc.queryForObject("SELECT l.id FROM localities l JOIN cities c ON c.id = l.city_id "
                + "WHERE c.name <> 'Bengaluru' ORDER BY l.slug LIMIT 1", UUID.class);
        for (var request : List.of(
                http.post().uri("/api/v1/properties").header("Authorization", ownerToken)
                        .body(listingBody(List.of("https://cdn.test/1.jpg"), Map.of("localityId", elsewhere))),
                http.put().uri("/api/v1/properties/{id}", id).header("Authorization", ownerToken)
                        .body(listingBody(List.of("https://cdn.test/1.jpg"), Map.of("localityId", elsewhere))))) {
            var mismatch = request.retrieve().toEntity(JsonNode.class);
            assertThat(mismatch.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(mismatch.getBody().get("code").asString()).isEqualTo("validation_failed");
            assertThat(mismatch.getBody().get("errors").get(0).get("field").asString()).isEqualTo("localityId");
            assertThat(mismatch.getBody().get("errors").get(0).get("code").asString())
                    .isEqualTo("locality_city_mismatch");
        }
        assertThat(jdbc.queryForObject("SELECT locality_id FROM properties WHERE id = ?", UUID.class, id))
                .isEqualTo(koramangala);

        // The seller's own views carry the same identity.
        JsonNode manage = http.get().uri("/api/v1/properties/{id}/manage", id).header("Authorization", ownerToken)
                .retrieve().body(JsonNode.class);
        assertThat(manage.get("ref").asString()).isEqualTo(ref);
        assertThat(manage.get("slug").asString()).isEqualTo(moved.get("slug").asString());
        JsonNode mine = http.get().uri("/api/v1/properties/mine").header("Authorization", ownerToken)
                .retrieve().body(JsonNode.class);
        JsonNode item = mine.get("content").valueStream()
                .filter(n -> n.get("id").asString().equals(id.toString())).findFirst().orElseThrow();
        assertThat(item.get("ref").asString()).isEqualTo(ref);
        assertThat(item.get("slug").asString()).isEqualTo(moved.get("slug").asString());
        assertThat(item.get("citySlug").asString()).isEqualTo("bengaluru");
        assertThat(item.get("localityUrlSlug").asString()).isEqualTo("koramangala");

        // The snapshot other services read carries them too, with the seller type.
        JsonNode snapshot = latestSnapshot(id);
        assertThat(snapshot.get("ref").asString()).isEqualTo(ref);
        assertThat(snapshot.get("slug").asString()).isEqualTo("3-bhk-apartment-for-rent-in-koramangala-bengaluru");
        assertThat(snapshot.get("citySlug").asString()).isEqualTo("bengaluru");
        assertThat(snapshot.get("localityUrlSlug").asString()).isEqualTo("koramangala");
        assertThat(snapshot.get("sellerType").asString()).isEqualTo("OWNER");

        // An agent's listing says so once the profile replica knows.
        replicate(Topics.USER, EventTypes.USER_UPDATED, owner, 1,
                new UserChanged(owner, owner + "@example.test", "Asha Agent", "+919800000001", true, Role.AGENT,
                        true));
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(jdbc.queryForObject(
                "SELECT seller_type FROM seller_profiles WHERE user_id = ?", String.class, owner))
                .isEqualTo("AGENT"));
        put(id, Map.of("title", "An agent's sunnier title for the flat"));
        assertThat(latestSnapshot(id).get("sellerType").asString()).isEqualTo("AGENT");
    }

    @Test
    void closedTimeAndViewFlushes() {
        UUID id = create();
        assertThat(goLive(id).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(jdbc.queryForObject("SELECT closed_at FROM properties WHERE id = ?", java.sql.Timestamp.class, id)).isNull();

        // Folding views in is not an edit: updated_at stays.
        java.sql.Timestamp updatedAt = jdbc.queryForObject("SELECT updated_at FROM properties WHERE id = ?", java.sql.Timestamp.class, id);
        new org.springframework.transaction.support.TransactionTemplate(transactions)
                .executeWithoutResult(status -> properties.incrementViewCount(id, 5));
        assertThat(jdbc.queryForObject("SELECT view_count FROM properties WHERE id = ?", Long.class, id))
                .isEqualTo(5L);
        assertThat(jdbc.queryForObject("SELECT updated_at FROM properties WHERE id = ?", java.sql.Timestamp.class, id))
                .isEqualTo(updatedAt);

        var rented = http.patch().uri("/api/v1/properties/{id}/status", id).header("Authorization", ownerToken)
                .body(Map.of("status", "RENTED", "reason", "RENTED_ON_NIVAS")).retrieve().toBodilessEntity();
        assertThat(rented.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(jdbc.queryForObject("SELECT closed_at FROM properties WHERE id = ?", java.sql.Timestamp.class, id))
                .isNotNull();
    }

    @Test
    void publicDetailIsPrivateAndViewsComeFromTheBeacon() {
        replicate(Topics.USER, EventTypes.USER_UPDATED, owner, 1,
                new UserChanged(owner, owner + "@example.test", "Priya Sharma", "+919800000000", true, Role.OWNER,
                        true));
        await().atMost(TIMEOUT).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM seller_profiles WHERE user_id = ?", Long.class, owner) == 1);
        UUID id = create();
        assertThat(goLive(id).getStatusCode()).isEqualTo(HttpStatus.OK);

        // Anonymous: no owner id, no phone, no email, no view count, coordinates to 2 places.
        var anonymous = http.get().uri("/api/v1/properties/{id}", id).retrieve().toEntity(String.class);
        assertThat(anonymous.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(anonymous.getHeaders().getCacheControl()).isEqualTo("public, max-age=60");
        assertThat(anonymous.getBody()).doesNotContain(owner.toString()).doesNotContain("@")
                .doesNotContain("viewCount").doesNotContain("\"owner\"");
        // Ids are not phone numbers, even when a stretch of hex happens to be all digits.
        String raw = anonymous.getBody().replaceAll("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", "");
        assertThat(java.util.regex.Pattern.compile("(\\+91[\\s-]?)?[6-9]\\d{9}").matcher(raw).find()).as(raw)
                .isFalse();
        JsonNode detail = codec.objectMapper().readTree(anonymous.getBody());
        assertThat(detail.get("ref").asString()).matches("^[0-9abcdefghjkmnpqrstvwxyz]{8}$");
        assertThat(detail.get("seller").get("type").asString()).isEqualTo("OWNER");
        assertThat(detail.get("latitude").asDouble()).isEqualTo(12.97);

        // The owner still sees everything on /manage.
        JsonNode manage = http.get().uri("/api/v1/properties/{id}/manage", id).header("Authorization", ownerToken)
                .retrieve().body(JsonNode.class);
        assertThat(manage.get("owner").get("phone").asString()).isEqualTo("+919800000000");
        assertThat(manage.has("viewCount")).isTrue();

        // Reading the detail counts nothing; the beacon counts once per viewer.
        for (int i = 0; i < 5; i++) {
            http.get().uri("/api/v1/properties/{id}", id).retrieve().toBodilessEntity();
        }
        flusher.flush();
        assertThat(viewCount(id)).isZero();

        String viewer = UUID.randomUUID().toString();
        assertThat(beacon(id, viewer, "Mozilla/5.0 (X11; Linux x86_64) Chrome/131.0", null).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(beacon(id, viewer, "Mozilla/5.0 (X11; Linux x86_64) Chrome/131.0", null).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        flusher.flush();
        assertThat(viewCount(id)).isEqualTo(1);

        assertThat(beacon(id, UUID.randomUUID().toString(),
                "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)", null).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(beacon(id, UUID.randomUUID().toString(), "Mozilla/5.0 Chrome/131.0", ownerToken)
                .getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        flusher.flush();
        assertThat(viewCount(id)).isEqualTo(1);

        var unknown = http.post().uri("/api/v1/properties/{id}/views", UUID.randomUUID())
                .header("X-Viewer-Id", viewer).retrieve().toEntity(JsonNode.class);
        assertThat(unknown.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(unknown.getBody().get("code").asString()).isEqualTo("listing_not_found");

        // "Is this mine?"
        var own = http.get().uri("/api/v1/properties/{id}/viewer", id).header("Authorization", ownerToken)
                .retrieve().toEntity(JsonNode.class);
        assertThat(own.getBody().get("own").asBoolean()).isTrue();
        assertThat(own.getHeaders().getCacheControl()).isEqualTo("private, no-store");
        String stranger = TestTokens.bearer(TestTokens.user(UUID.randomUUID(), Role.SEEKER));
        assertThat(http.get().uri("/api/v1/properties/{id}/viewer", id).header("Authorization", stranger)
                .retrieve().body(JsonNode.class).get("own").asBoolean()).isFalse();
        assertThat(http.get().uri("/api/v1/properties/{id}/viewer", id).retrieve().toBodilessEntity()
                .getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void uploadsAreOffByDefaultAndLinksStillWork() {
        JsonNode readiness = http.get().uri("/actuator/health/readiness").retrieve().body(JsonNode.class);
        assertThat(readiness.get("components").get("media").get("details").get("media").asString())
                .isEqualTo("disabled");

        // BE1-14: no storage configured here, so the form shows link inputs.
        var config = http.get().uri("/api/v1/media/config").retrieve().toEntity(JsonNode.class);
        assertThat(config.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(config.getHeaders().getCacheControl()).isEqualTo("public, max-age=300");
        assertThat(config.getBody().get("enabled").asBoolean()).isFalse();
        assertThat(config.getBody().get("types")).hasSize(3);
        var refused = http.post().uri("/api/v1/media/uploads").header("Authorization", ownerToken)
                .body(Map.of("contentType", "image/jpeg", "sizeBytes", 1000)).retrieve().toEntity(JsonNode.class);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(refused.getBody().get("code").asString()).isEqualTo("uploads_disabled");
        assertThat(goLive(create()).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void anAgentsListingSaysAgent() {
        UUID agent = UUID.randomUUID();
        String agentToken = TestTokens.bearer(TestTokens.user(agent, Role.AGENT));
        replicate(Topics.USER, EventTypes.USER_UPDATED, agent, 1,
                new UserChanged(agent, agent + "@example.test", "Ravi Kumar", "+919800000002", true, Role.AGENT,
                        true, true, "Southside Homes", "PRM/KA/RERA/1", "Karnataka"));
        await().atMost(TIMEOUT).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM seller_profiles WHERE user_id = ?", Long.class, agent) == 1);
        JsonNode created = http.post().uri("/api/v1/properties").header("Authorization", agentToken)
                .body(listingBody(List.of("https://cdn.test/1.jpg"))).retrieve().body(JsonNode.class);
        UUID id = UUID.fromString(created.get("id").asString());
        http.patch().uri("/api/v1/properties/{id}/status", id).header("Authorization", agentToken)
                .body(Map.of("status", "PENDING_REVIEW")).retrieve().toBodilessEntity();
        http.patch().uri("/api/v1/properties/{id}/status", id).header("Authorization", agentToken)
                .body(Map.of("status", "ACTIVE")).retrieve().toBodilessEntity();

        JsonNode seller = http.get().uri("/api/v1/properties/{id}", id).retrieve().body(JsonNode.class).get("seller");
        assertThat(seller.get("type").asString()).isEqualTo("AGENT");
        assertThat(seller.get("displayName").asString()).isEqualTo("Ravi K.");
        assertThat(seller.get("agencyName").asString()).isEqualTo("Southside Homes");
    }

    /** BE1-16 (F-27, UAT-219 API): a private address stays out of every public payload. */
    @Test
    void addressesArePrivateUnlessTheSellerChooses() {
        Map<String, Object> where = Map.of("addressLine", "12, 80 Feet Road", "latitude", 12.9352,
                "longitude", 77.6245);
        var created = http.post().uri("/api/v1/properties").header("Authorization", ownerToken)
                .body(listingBody(List.of("https://cdn.test/1.jpg"), where)).retrieve().body(JsonNode.class);
        UUID id = UUID.fromString(created.get("id").asString());
        assertThat(created.get("addressVisibility").asString()).isEqualTo("PRIVATE");
        assertThat(goLive(id).getStatusCode()).isEqualTo(HttpStatus.OK);
        String ref = jdbc.queryForObject("SELECT public_ref FROM properties WHERE id = ?", String.class, id);

        // The owner sees it all.
        JsonNode manage = http.get().uri("/api/v1/properties/{id}/manage", id).header("Authorization", ownerToken)
                .retrieve().body(JsonNode.class);
        assertThat(manage.get("addressLine").asString()).isEqualTo("12, 80 Feet Road");
        assertThat(manage.get("latitude").asDouble()).isEqualTo(12.9352);

        // Public detail, SEO detail and the snapshot search indexes: no address, 2 decimals.
        String detail = http.get().uri("/api/v1/properties/{id}", id).retrieve().body(String.class);
        JsonNode seo = http.get().uri("/api/v1/seo/listings/{ref}", ref).retrieve().body(JsonNode.class);
        JsonNode snapshot = latestSnapshot(id);
        assertThat(detail).doesNotContain("80 Feet Road");
        assertThat(seo.toString()).doesNotContain("80 Feet Road");
        assertThat(snapshot.toString()).doesNotContain("80 Feet Road");
        for (JsonNode payload : List.of(codec.objectMapper().readTree(detail), seo, snapshot)) {
            assertThat(payload.get("addressVisibility").asString()).isEqualTo("PRIVATE");
            assertThat(payload.get("addressLine").isNull()).as(payload.toString()).isTrue();
            assertThat(payload.get("latitude").asDouble()).isEqualTo(12.94);
            assertThat(payload.get("longitude").asDouble()).isEqualTo(77.62);
        }

        // Lead-service still gets the address, for the buyer who reveals it.
        JsonNode contact = http.get().uri("/internal/listings/{id}/contact", id)
                .header("Authorization", TestTokens.bearer(TestTokens.service("lead-service")))
                .retrieve().body(JsonNode.class);
        assertThat(contact.get("addressLine").asString()).isEqualTo("12, 80 Feet Road");
        assertThat(contact.get("addressVisibility").asString()).isEqualTo("PRIVATE");

        // Made public: the address and 3 decimals; leaving the field out later keeps the choice.
        Map<String, Object> visible = new java.util.HashMap<>(where);
        visible.put("addressVisibility", "PUBLIC");
        assertThat(put(id, visible).get("addressVisibility").asString()).isEqualTo("PUBLIC");
        assertThat(put(id, where).get("addressVisibility").asString()).isEqualTo("PUBLIC");
        JsonNode shown = http.get().uri("/api/v1/seo/listings/{ref}", ref).retrieve().body(JsonNode.class);
        assertThat(shown.get("addressLine").asString()).isEqualTo("12, 80 Feet Road");
        assertThat(shown.get("latitude").asDouble()).isEqualTo(12.935);
        JsonNode publicDetail = http.get().uri("/api/v1/properties/{id}", id).retrieve().body(JsonNode.class);
        assertThat(publicDetail.get("addressLine").asString()).isEqualTo("12, 80 Feet Road");
        assertThat(latestSnapshot(id).get("addressLine").asString()).isEqualTo("12, 80 Feet Road");
        assertThat(latestSnapshot(id).get("addressVisibility").asString()).isEqualTo("PUBLIC");

        // An agent's address is public unless they say otherwise.
        UUID agent = UUID.randomUUID();
        String agentToken = TestTokens.bearer(TestTokens.user(agent, Role.AGENT));
        JsonNode agents = http.post().uri("/api/v1/properties").header("Authorization", agentToken)
                .body(listingBody(List.of("https://cdn.test/1.jpg"), where)).retrieve().body(JsonNode.class);
        assertThat(agents.get("addressVisibility").asString()).isEqualTo("PUBLIC");
        Map<String, Object> hidden = new java.util.HashMap<>(where);
        hidden.put("addressVisibility", "PRIVATE");
        JsonNode agentsPrivate = http.post().uri("/api/v1/properties").header("Authorization", agentToken)
                .body(listingBody(List.of("https://cdn.test/1.jpg"), hidden)).retrieve().body(JsonNode.class);
        assertThat(agentsPrivate.get("addressVisibility").asString()).isEqualTo("PRIVATE");
    }

    /** BE1-16 (F-30, UAT-223 API): an under-construction sale in a listed state needs the project's RERA id. */
    @Test
    void anUnderConstructionSaleInARequiredStateNeedsItsReraId() {
        Map<String, Object> project = new java.util.HashMap<>(Map.of("listingType", "SALE", "price", 15400000,
                "possessionStatus", "UNDER_CONSTRUCTION", "city", "Mumbai", "state", "Maharashtra",
                "latitude", 19.08, "longitude", 72.88));
        var refused = http.post().uri("/api/v1/properties").header("Authorization", ownerToken)
                .body(listingBody(List.of("https://cdn.test/1.jpg"), project)).retrieve().toEntity(JsonNode.class);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(refused.getBody().get("errors").get(0).get("field").asString()).isEqualTo("reraId");
        assertThat(refused.getBody().get("errors").get(0).get("code").asString()).isEqualTo("project_rera_required");

        // Ready homes, rentals and other states are not asked.
        Map<String, Object> ready = new java.util.HashMap<>(project);
        ready.put("possessionStatus", "READY_TO_MOVE");
        assertThat(http.post().uri("/api/v1/properties").header("Authorization", ownerToken)
                .body(listingBody(List.of("https://cdn.test/1.jpg"), ready)).retrieve().toBodilessEntity()
                .getStatusCode()).isEqualTo(HttpStatus.CREATED);
        Map<String, Object> elsewhere = new java.util.HashMap<>(project);
        elsewhere.putAll(Map.of("city", "Bengaluru", "state", "Karnataka", "latitude", 12.97, "longitude", 77.59));
        assertThat(http.post().uri("/api/v1/properties").header("Authorization", ownerToken)
                .body(listingBody(List.of("https://cdn.test/1.jpg"), elsewhere)).retrieve().toBodilessEntity()
                .getStatusCode()).isEqualTo(HttpStatus.CREATED);

        project.put("reraId", "P51800012345");
        JsonNode created = http.post().uri("/api/v1/properties").header("Authorization", ownerToken)
                .body(listingBody(List.of("https://cdn.test/1.jpg"), project)).retrieve().body(JsonNode.class);
        UUID id = UUID.fromString(created.get("id").asString());
        assertThat(goLive(id).getStatusCode()).isEqualTo(HttpStatus.OK);
        String ref = jdbc.queryForObject("SELECT public_ref FROM properties WHERE id = ?", String.class, id);
        assertThat(http.get().uri("/api/v1/seo/listings/{ref}", ref).retrieve().body(JsonNode.class)
                .get("reraId").asString()).isEqualTo("P51800012345");

        // Taking the id off a live project is refused like a new one.
        project.put("reraId", "");
        var cleared = http.put().uri("/api/v1/properties/{id}", id).header("Authorization", ownerToken)
                .body(listingBody(List.of("https://cdn.test/1.jpg"), project)).retrieve().toEntity(JsonNode.class);
        assertThat(cleared.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(cleared.getBody().get("errors").get(0).get("code").asString()).isEqualTo("project_rera_required");
    }

    /** BE1-17 (F-14, UAT-190 API): the PIN code must fit the city; no map pin means the locality's centre. */
    @Test
    void pincodesFitTheCityAndLocalitiesGiveTheMapPosition() {
        var mismatch = http.post().uri("/api/v1/properties").header("Authorization", ownerToken)
                .body(listingBody(List.of("https://cdn.test/1.jpg"), Map.of("pincode", "366607")))
                .retrieve().toEntity(JsonNode.class);
        assertThat(mismatch.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(mismatch.getBody().get("code").asString()).isEqualTo("validation_failed");
        assertThat(mismatch.getBody().get("errors").get(0).get("field").asString()).isEqualTo("pincode");
        assertThat(mismatch.getBody().get("errors").get(0).get("code").asString())
                .isEqualTo("pincode_city_mismatch");
        assertThat(http.post().uri("/api/v1/properties").header("Authorization", ownerToken)
                .body(listingBody(List.of("https://cdn.test/1.jpg"), Map.of("pincode", "562157")))
                .retrieve().toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.CREATED);

        UUID koramangala = jdbc.queryForObject("SELECT id FROM localities WHERE slug = 'bengaluru-koramangala'",
                UUID.class);
        Map<String, Object> noPin = new java.util.HashMap<>(Map.of("localityId", koramangala, "pincode", "560034"));
        noPin.put("latitude", null);
        noPin.put("longitude", null);
        JsonNode created = http.post().uri("/api/v1/properties").header("Authorization", ownerToken)
                .body(listingBody(List.of("https://cdn.test/1.jpg"), noPin)).retrieve().body(JsonNode.class);
        Map<String, Object> centre = jdbc.queryForMap(
                "SELECT latitude, longitude FROM localities WHERE id = ?", koramangala);
        assertThat(created.get("latitude").asDouble()).isEqualTo(((Number) centre.get("latitude")).doubleValue());
        assertThat(created.get("longitude").asDouble()).isEqualTo(((Number) centre.get("longitude")).doubleValue());
        assertThat(goLive(UUID.fromString(created.get("id").asString())).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    /** BE1-22 (F-46, UAT-239 listing part): enquiries-only and the conquest opt-out travel everywhere. */
    @Test
    void contactSettingsReachTheDetailTheSnapshotAndTheContactLookup() {
        UUID id = create();
        JsonNode created = http.get().uri("/api/v1/properties/{id}/manage", id).header("Authorization", ownerToken)
                .retrieve().body(JsonNode.class);
        assertThat(created.get("contactPreference").asString()).isEqualTo("PHONE_AND_ENQUIRY");
        assertThat(created.get("conquestOptOut").asBoolean()).isFalse();
        assertThat(goLive(id).getStatusCode()).isEqualTo(HttpStatus.OK);
        String ref = jdbc.queryForObject("SELECT public_ref FROM properties WHERE id = ?", String.class, id);

        JsonNode updated = put(id, Map.of("contactPreference", "ENQUIRY_ONLY", "conquestOptOut", true));
        assertThat(updated.get("contactPreference").asString()).isEqualTo("ENQUIRY_ONLY");
        assertThat(updated.get("conquestOptOut").asBoolean()).isTrue();
        JsonNode snapshot = latestSnapshot(id);
        assertThat(snapshot.get("contactPreference").asString()).isEqualTo("ENQUIRY_ONLY");
        assertThat(snapshot.get("conquestOptOut").asBoolean()).isTrue();
        assertThat(http.get().uri("/api/v1/seo/listings/{ref}", ref).retrieve().body(JsonNode.class)
                .get("contactPreference").asString()).isEqualTo("ENQUIRY_ONLY");
        assertThat(http.get().uri("/internal/listings/{id}/contact", id)
                .header("Authorization", TestTokens.bearer(TestTokens.service("lead-service")))
                .retrieve().body(JsonNode.class).get("contactPreference").asString()).isEqualTo("ENQUIRY_ONLY");

        // Leaving them out of a later edit keeps them; an unknown value is refused.
        JsonNode kept = put(id, Map.of("title", "Bright 2 BHK near the metro, newly painted"));
        assertThat(kept.get("contactPreference").asString()).isEqualTo("ENQUIRY_ONLY");
        assertThat(kept.get("conquestOptOut").asBoolean()).isTrue();
        var unknown = http.put().uri("/api/v1/properties/{id}", id).header("Authorization", ownerToken)
                .body(listingBody(List.of("https://cdn.test/1.jpg"), Map.of("contactPreference", "PIGEON")))
                .retrieve().toEntity(JsonNode.class);
        assertThat(unknown.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(put(id, Map.of("contactPreference", "PHONE_AND_ENQUIRY", "conquestOptOut", false))
                .get("contactPreference").asString()).isEqualTo("PHONE_AND_ENQUIRY");
    }

    private org.springframework.http.ResponseEntity<Void> beacon(UUID id, String viewerId, String userAgent,
            String token) {
        var request = http.post().uri("/api/v1/properties/{id}/views", id).header("X-Viewer-Id", viewerId)
                .header("User-Agent", userAgent);
        if (token != null) {
            request = request.header("Authorization", token);
        }
        return request.retrieve().toBodilessEntity();
    }

    private long viewCount(UUID id) {
        return jdbc.queryForObject("SELECT view_count FROM properties WHERE id = ?", Long.class, id);
    }

    private JsonNode put(UUID id, Map<String, Object> overrides) {
        var response = http.put().uri("/api/v1/properties/{id}", id).header("Authorization", ownerToken)
                .body(listingBody(List.of("https://cdn.test/1.jpg"), overrides)).retrieve().toEntity(JsonNode.class);
        assertThat(response.getStatusCode()).as("update: %s", response.getBody()).isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    private JsonNode latestSnapshot(UUID id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT payload FROM outbox_events WHERE aggregate_id = ? ORDER BY id", id.toString());
        return codec.read(json(rows.getLast().get("payload"))).payload();
    }

    private UUID create() {
        JsonNode created = http.post().uri("/api/v1/properties").header("Authorization", ownerToken)
                .body(listingBody(List.of("https://cdn.test/1.jpg"))).retrieve().body(JsonNode.class);
        return UUID.fromString(created.get("id").asString());
    }

    private static Map<String, Object> listingBody(List<String> imageUrls) {
        return listingBody(imageUrls, Map.of());
    }

    private static Map<String, Object> listingBody(List<String> imageUrls, Map<String, Object> overrides) {
        Map<String, Object> body = new java.util.HashMap<>(Map.ofEntries(
                Map.entry("title", "Bright 2 BHK near the metro"),
                Map.entry("description", "Sunny flat, quiet street, five minutes from the station."),
                Map.entry("listingType", "RENT"), Map.entry("propertyType", "APARTMENT"),
                Map.entry("price", 40000), Map.entry("bedrooms", 2), Map.entry("bathrooms", 2),
                Map.entry("carpetAreaSqft", 900), Map.entry("city", "Bengaluru"), Map.entry("state", "Karnataka"),
                Map.entry("latitude", 12.97), Map.entry("longitude", 77.59),
                Map.entry("images", imageUrls.stream().map(url -> Map.of("url", url)).toList())));
        body.putAll(overrides);
        return body;
    }

    private org.springframework.http.ResponseEntity<String> goLive(UUID id) {
        http.patch().uri("/api/v1/properties/{id}/status", id).header("Authorization", ownerToken)
                .body(Map.of("status", "PENDING_REVIEW")).retrieve().toBodilessEntity();
        return http.patch().uri("/api/v1/properties/{id}/status", id).header("Authorization", ownerToken)
                .body(Map.of("status", "ACTIVE")).retrieve().toEntity(String.class);
    }

    private void replicate(String topic, String type, UUID aggregate, long version, Object payload) {
        var envelope = codec.envelope(type, aggregate.toString(), version, payload);
        kafka.send(topic, aggregate.toString(), codec.write(envelope)).join();
    }

    private static String json(Object pgObject) {
        return pgObject.toString();
    }
}
