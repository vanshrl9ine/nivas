package com.nivas.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.RestClient;

import com.nivas.billing.gateway.MockPaymentGateway;
import com.nivas.common.Slugs;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.identity.Role;
import com.nivas.messaging.EventCodec;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;

import tools.jackson.databind.JsonNode;

/**
 * Launch contract for the catalogue (backlog §3.14; QA1-G, written red first).
 *
 * <p>Pairs with BE2-07 (no paid "verified", nothing deactivated), BE2-13 (a package is on sale only when every
 * surface it books is in {@code NIVAS_PLACEMENT_SURFACES_LIVE}), BE2-04 (a closed listing's placements are released;
 * admin cancel) and BE2-08 (webhook body cap). Tests waiting on an unmerged ticket are listed in
 * {@code scripts/contract/it-pending.properties}.
 *
 * <p>The expected catalogue is computed from the configured surface list and the {@code package_surfaces} reference
 * data, not from the gate's own code, so the test follows whatever ops put in the variable. Listings arrive as
 * {@code listing.changed} events on Kafka, the way they do in production. Runs in the same application context as
 * {@code BillingFlowIT} (same annotations), so it starts no extra containers.
 */
@RequiresDocker
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({ Containers.Postgres.class, Containers.Kafka.class })
@ExtendWith(CheckoutGatewayContractIT.Pending.class)
class CatalogueContractIT {

    static final Duration REPLICA = Duration.ofSeconds(30);

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    Environment env;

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

    /** UAT-139, UAT-140: the pricing page lists exactly the packages whose surfaces are all live. */
    @Test
    void onlyPackagesWhoseSurfacesAreAllLiveAreListed() {
        Map<String, Set<String>> surfaces = surfacesByPackage();
        Set<String> expected = surfaces.entrySet().stream().filter(e -> allLive(e.getValue()))
                .map(Map.Entry::getKey).collect(Collectors.toCollection(TreeSet::new));

        assertThat(listedCodes()).as("listed with surfaces live = %s", liveSurfaces())
                .containsExactlyInAnyOrderElementsOf(expected);
        // Listing packs book no surface and are always on sale.
        surfaces.forEach((code, booked) -> {
            if (booked.isEmpty()) {
                assertThat(expected).as("listing pack %s", code).contains(code);
            }
        });
    }

    /** UAT-139: a package with any surface not live cannot be bought, and the refusal leaves nothing behind. */
    @Test
    void aGatedPackageCannotBeBought() {
        Set<String> gated = surfacesByPackage().entrySet().stream().filter(e -> !allLive(e.getValue()))
                .map(Map.Entry::getKey).collect(Collectors.toCollection(TreeSet::new));
        assertThat(gated).as("the launch default keeps some surfaces off sale").isNotEmpty();

        UUID seller = UUID.randomUUID();
        UUID listing = activeListing(seller, city("Gatedpur"));
        for (String code : gated) {
            ResponseEntity<JsonNode> r = checkout(seller, code, listing);
            assertThat(r.getStatusCode().value()).as("%s: %s", code, r.getBody()).isEqualTo(409);
            assertThat(r.getBody().path("code").asString()).as(code).isEqualTo("package_unavailable");
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM orders WHERE user_id = ?", Long.class, seller))
                .isZero();
    }

    /** UAT-140: everything that is listed can be bought (paid plans are on in this context). */
    @Test
    void everyListedPricedPackageCanBeBought() {
        assertThat(env.getProperty("nivas.payments.paid-plans-enabled", Boolean.class)).isTrue();
        Map<String, Set<String>> surfaces = surfacesByPackage();
        for (JsonNode pkg : packages()) {
            String code = pkg.path("code").asString();
            if (pkg.path("pricePaise").asLong() == 0) {
                continue;
            }
            UUID seller = UUID.randomUUID();
            UUID listing = surfaces.get(code).isEmpty() ? null : activeListing(seller, city("Buypur"));
            ResponseEntity<JsonNode> r = checkout(seller, code, listing);
            assertThat(r.getStatusCode().value()).as("%s: %s", code, r.getBody()).isEqualTo(201);
            assertThat(gatewayOrderId(r.getBody())).as(code).isNotBlank();
        }
    }

    /** DEC-12: sale is controlled by the gate only; no package is deactivated, listed or not. */
    @Test
    void nothingIsDeactivated() {
        assertThat(jdbc.queryForList("SELECT code FROM packages WHERE NOT active", String.class)).isEmpty();
        assertThat(surfacesByPackage().keySet()).contains("FREE_LISTING", "LISTING_5", "LISTING_25", "BOOST_SEARCH",
                "BOOST_CITY_HOME", "AUDIENCE_MAXIMIZER", "BOOST_LOCALITY", "CONQUEST", "SEARCH_SPOTLIGHT",
                "ALERT_SPONSOR");
    }

    /** UAT-047, DEC-05: no package grants or promises a "verified" badge, on sale or not; buying one grants none. */
    @Test
    void noPackageSellsVerified() {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM packages WHERE auto_verify", Long.class)).isZero();
        assertThat(jdbc.queryForList("SELECT code FROM packages WHERE name ~* 'verif' OR description ~* 'verif'",
                String.class)).isEmpty();
        for (JsonNode pkg : packages()) {
            assertThat(pkg.path("autoVerify").asBoolean(false)).as("%s autoVerify", pkg.path("code")).isFalse();
            assertThat(pkg.toString().toLowerCase(Locale.ROOT)).as("%s copy", pkg.path("code"))
                    .doesNotContain("verified badge");
        }

        UUID seller = UUID.randomUUID();
        JsonNode order = checkout(seller, "LISTING_5", null).getBody();
        assertThat(pay(gatewayOrderId(order)).path("fulfilled").asBoolean()).isTrue();
        ResponseEntity<JsonNode> entitlements = get("/api/v1/me/entitlements", seller, Role.OWNER);
        assertThat(entitlements.getStatusCode().value()).isEqualTo(200);
        assertThat(entitlements.getBody().path("packageCode").asString()).isEqualTo("LISTING_5");
        assertThat(entitlements.getBody().path("autoVerify").asBoolean(false)).isFalse();
        assertThat(jdbc.queryForList("SELECT payload::text FROM outbox_events WHERE aggregate_id = ?"
                + " AND event_type = ?", String.class, seller.toString(), EventTypes.ENTITLEMENT_CHANGED))
                .isNotEmpty().allSatisfy(p -> assertThat(p).doesNotContainPattern("\"autoVerify\":\\s*true"));
    }

    /**
     * UAT-171, UAT-028: a boosted listing that closes gives its slot back at once; the order shows the placement
     * released and a credit note, and the listing is no longer served.
     */
    @Test
    void placementsAreReleasedWhenTheirListingCloses() {
        UUID seller = UUID.randomUUID();
        String city = city("Closepur");
        String scope = Slugs.slugify(city);
        UUID listing = activeListing(seller, city);
        int before = freeFeatured(scope);

        JsonNode order = checkout(seller, "BOOST_CITY_HOME", listing).getBody();
        assertThat(pay(gatewayOrderId(order)).path("fulfilled").asBoolean()).isTrue();
        assertThat(freeFeatured(scope)).isEqualTo(before - 1);
        assertThat(live("CITY_HOME_FEATURED", scope)).contains(listing.toString());

        publishListing(listing, seller, 2, "ARCHIVED", city);
        await().atMost(REPLICA).until(() -> "ARCHIVED".equals(replicaStatus(listing)));
        // Released with the replica update: the slot is back within 2 s of the listing closing (BE2-04).
        await().atMost(Duration.ofSeconds(2)).pollInterval(Duration.ofMillis(100))
                .until(() -> freeFeatured(scope) == before);
        assertThat(live("CITY_HOME_FEATURED", scope)).doesNotContain(listing.toString());

        JsonNode view = get("/api/v1/orders/" + orderId(order), seller, Role.OWNER).getBody();
        assertThat(view.path("placements").isArray()).as("order placements: %s", view).isTrue();
        assertThat(view.path("placements").valueStream().map(p -> p.path("status").asString()).toList())
                .isNotEmpty().allMatch("RELEASED"::equals);
        assertThat(view.path("creditNotes").size()).as("credit notes: %s", view).isEqualTo(1);
    }

    /** UAT-238: an admin can cancel one placement to give its slot back; nobody else can. */
    @Test
    void anAdminCancelReleasesTheSlot() {
        UUID seller = UUID.randomUUID();
        String city = city("Cancelpur");
        String scope = Slugs.slugify(city);
        UUID listing = activeListing(seller, city);
        int before = freeFeatured(scope);
        JsonNode order = checkout(seller, "BOOST_CITY_HOME", listing).getBody();
        pay(gatewayOrderId(order));
        JsonNode view = get("/api/v1/orders/" + orderId(order), seller, Role.OWNER).getBody();
        assertThat(view.path("placements").size()).as("order placements: %s", view).isEqualTo(1);
        String cancel = "/api/v1/admin/placements/" + view.path("placements").get(0).path("placementId").asString()
                + "/cancel";

        assertThat(post(cancel, seller, Role.OWNER, Map.of()).getStatusCode().value()).isEqualTo(403);
        assertThat(freeFeatured(scope)).isEqualTo(before - 1);
        // B2-W2-6 (DEC-92 f): the admin says why; the reason is audited with the admin
        assertThat(post(cancel, UUID.randomUUID(), Role.ADMIN, Map.of("reason", "qa1 contract: listing taken down"))
                .getStatusCode().value()).isEqualTo(204);
        assertThat(freeFeatured(scope)).isEqualTo(before);
        assertThat(live("CITY_HOME_FEATURED", scope)).doesNotContain(listing.toString());
        assertThat(get("/api/v1/orders/" + orderId(order), seller, Role.OWNER).getBody().path("placements").get(0)
                .path("status").asString()).isEqualTo("RELEASED");
    }

    /** §3.14: webhook bodies above 64 KB are refused before they are read, signed or not. */
    @Test
    void oversizedWebhookIs413() {
        String eventId = "evt_big" + System.nanoTime();
        String body = "{\"id\":\"" + eventId + "\",\"event\":\"payment.captured\",\"padding\":\""
                + "x".repeat(70 * 1024) + "\"}";
        ResponseEntity<JsonNode> r = http.post().uri("/api/v1/payments/webhook")
                .contentType(MediaType.APPLICATION_JSON).header("X-Nivas-Signature", gateway.signForTesting(body))
                .body(body).retrieve().toEntity(JsonNode.class);
        assertThat(r.getStatusCode().value()).isEqualTo(413);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_events WHERE event_id = ?",
                Long.class, eventId)).isZero();
    }

    // ------------------------------------------------------------------------------------------ helpers

    private Set<String> liveSurfaces() {
        String raw = env.getProperty("nivas.placements.surfaces-live", "");
        return Arrays.stream(raw.split(",")).map(String::trim).filter(s -> !s.isEmpty())
                .map(s -> s.toUpperCase(Locale.ROOT)).collect(Collectors.toSet());
    }

    /** ALERT_EMAIL also needs real email (BE2-13). */
    private boolean allLive(Set<String> booked) {
        Set<String> live = liveSurfaces();
        boolean smtp = "smtp".equalsIgnoreCase(env.getProperty("nivas.placements.email-provider", "").trim());
        return booked.stream().allMatch(s -> live.contains(s) && (!"ALERT_EMAIL".equals(s) || smtp));
    }

    private Map<String, Set<String>> surfacesByPackage() {
        Map<String, Set<String>> out = new LinkedHashMap<>();
        jdbc.query("SELECT p.code, s.surface FROM packages p LEFT JOIN package_surfaces s ON s.package_id = p.id",
                rs -> {
                    Set<String> set = out.computeIfAbsent(rs.getString(1), k -> new TreeSet<>());
                    if (rs.getString(2) != null) {
                        set.add(rs.getString(2));
                    }
                });
        return out;
    }

    private List<JsonNode> packages() {
        ResponseEntity<JsonNode> r = http.get().uri("/api/v1/packages").retrieve().toEntity(JsonNode.class);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        return StreamSupport.stream(r.getBody().spliterator(), false).toList();
    }

    private Set<String> listedCodes() {
        return packages().stream().map(p -> p.path("code").asString()).collect(Collectors.toSet());
    }

    private int freeFeatured(String scope) {
        ResponseEntity<JsonNode> r = http.get().uri(b -> b.path("/api/v1/packages").queryParam("scope", scope).build())
                .retrieve().toEntity(JsonNode.class);
        for (JsonNode pkg : r.getBody()) {
            if ("BOOST_CITY_HOME".equals(pkg.path("code").asString())) {
                JsonNode free = pkg.path("freeSlots").path("CITY_HOME_FEATURED");
                if (free.isMissingNode()) {
                    // §3.14 shape: preview[{surface, freeSlots}]
                    for (JsonNode p : pkg.path("preview")) {
                        if ("CITY_HOME_FEATURED".equals(p.path("surface").asString())) {
                            return p.path("freeSlots").asInt();
                        }
                    }
                }
                return free.asInt();
            }
        }
        throw new AssertionError("BOOST_CITY_HOME is not on sale: " + r.getBody());
    }

    private String live(String surface, String scope) {
        ResponseEntity<JsonNode> r = http.get().uri(b -> b.path("/internal/placements/live")
                        .queryParam("surface", surface).queryParam("scope", scope).build())
                .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.service("search-service")))
                .retrieve().toEntity(JsonNode.class);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        return r.getBody().path("listingIds").toString();
    }

    /** Sends both field names: §3.14 says {@code listingId}, the pre-BE2-19 request {@code propertyId}. */
    private ResponseEntity<JsonNode> checkout(UUID seller, String code, UUID listing) {
        Map<String, Object> body = new HashMap<>();
        body.put("packageCode", code);
        if (listing != null) {
            body.put("listingId", listing.toString());
            body.put("propertyId", listing.toString());
        }
        return http.post().uri("/api/v1/checkout")
                .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.user(seller, Role.OWNER)))
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toEntity(JsonNode.class);
    }

    static String gatewayOrderId(JsonNode checkout) {
        JsonNode nested = checkout.path("gateway").path("gatewayOrderId");
        return nested.isMissingNode() || nested.isNull() ? checkout.path("gatewayOrderId").asString()
                : nested.asString();
    }

    static String orderId(JsonNode checkout) {
        return checkout.path("orderId").asString();
    }

    /** A capture through the mock gateway, signed the way the mock signs it. */
    private JsonNode pay(String gatewayOrderId) {
        String body = """
                {"id":"evt_%s","event":"payment.captured","payload":{"payment":{"entity":\
                {"id":"pay_%s","order_id":"%s"}}}}"""
                .formatted(UUID.randomUUID(), UUID.randomUUID().toString().substring(0, 12), gatewayOrderId);
        ResponseEntity<JsonNode> r = http.post().uri("/api/v1/payments/webhook")
                .contentType(MediaType.APPLICATION_JSON).header("X-Nivas-Signature", gateway.signForTesting(body))
                .body(body).retrieve().toEntity(JsonNode.class);
        assertThat(r.getStatusCode().value()).as("webhook: %s", r.getBody()).isEqualTo(200);
        return r.getBody();
    }

    private ResponseEntity<JsonNode> get(String path, UUID user, Role role) {
        return http.get().uri(path).header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.user(user, role)))
                .retrieve().toEntity(JsonNode.class);
    }

    private ResponseEntity<JsonNode> post(String path, UUID user, Role role, Object body) {
        return http.post().uri(path).header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.user(user, role)))
                .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toEntity(JsonNode.class);
    }

    static String city(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private UUID activeListing(UUID owner, String city) {
        UUID id = UUID.randomUUID();
        publishListing(id, owner, 1, "ACTIVE", city);
        await().atMost(REPLICA).until(() -> "ACTIVE".equals(replicaStatus(id)));
        return id;
    }

    private String replicaStatus(UUID listing) {
        return jdbc.query("SELECT status FROM listing_ref WHERE id = ?", rs -> rs.next() ? rs.getString(1) : null,
                listing);
    }

    /**
     * A {@code listing.changed} event as listing-service publishes it. The payload is a map with the snapshot's
     * field names, so the test does not depend on the record's constructor.
     */
    void publishListing(UUID id, UUID owner, long version, String status, String city) {
        publishListing(codec, kafka, id, owner, version, status, city);
    }

    static void publishListing(EventCodec codec, KafkaTemplate<String, String> kafka, UUID id, UUID owner,
            long version, String status, String city) {
        Instant now = Instant.now();
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("id", id);
        s.put("version", version);
        s.put("ownerId", owner);
        s.put("status", status);
        s.put("title", "A catalogue test home");
        s.put("listingType", "RENT");
        s.put("propertyType", "APARTMENT");
        s.put("bedrooms", 2);
        s.put("price", 40000);
        s.put("priceNegotiable", false);
        s.put("localitySlug", Slugs.slugify(city) + "-centre");
        s.put("localityName", "Centre");
        s.put("city", city);
        s.put("state", "Karnataka");
        s.put("verified", false);
        s.put("viewCount", 0);
        s.put("imageCount", 1);
        s.put("qualityScore", 70);
        s.put("publishedAt", now);
        s.put("createdAt", now);
        s.put("updatedAt", now);
        String message = codec.write(codec.envelope(EventTypes.LISTING_CHANGED, id.toString(), version, s));
        kafka.send(Topics.LISTING, id.toString(), message).join();
    }
}
