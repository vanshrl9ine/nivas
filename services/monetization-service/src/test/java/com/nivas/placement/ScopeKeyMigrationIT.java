package com.nivas.placement;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.StreamSupport;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.RestClient;

import com.nivas.billing.gateway.MockPaymentGateway;
import com.nivas.contracts.identity.Role;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;

import tools.jackson.databind.JsonNode;

/**
 * Scope keys become slugs (BE2-14, T-05; UAT-156, UAT-165 API).
 *
 * <p>The schema is first migrated only up to V5 and loaded with placements,
 * replica rows and an unpaid order as round 1 wrote them (lowercased display
 * names, a locality key without its city). Then the remaining migrations run
 * and the application starts on the result, so the test reads the migrated
 * data through the same endpoints search-service and the web use.
 */
@RequiresDocker
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // BOOST_LOCALITY must be on sale for the checkout cases.
        "nivas.placements.surfaces-live=CITY_HOME_HERO,CITY_HOME_FEATURED,NATIONAL_HOME_HERO,LOCALITY_TOP" })
@Import({ Containers.Postgres.class, Containers.Kafka.class, ScopeKeyMigrationIT.RoundOneData.class })
class ScopeKeyMigrationIT {

    static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");

    static final UUID KORAMANGALA_HOME = UUID.randomUUID();
    static final UUID SAKET_HOME = UUID.randomUUID();
    static final UUID INDIRANAGAR_HOME = UUID.randomUUID();
    static final UUID SELLER = UUID.randomUUID();

    static final UUID BENGALURU_FEATURED = UUID.randomUUID();
    static final UUID KORAMANGALA_TOP = UUID.randomUUID();
    static final UUID DELHI_FEATURED = UUID.randomUUID();
    static final UUID INDIRANAGAR_TOP = UUID.randomUUID();
    static final UUID UNPAID_ORDER = UUID.randomUUID();

    /** Loads round-1 data between V5 and the rest of the migrations. */
    @TestConfiguration(proxyBeanMethods = false)
    static class RoundOneData {

        @Bean
        FlywayMigrationStrategy migrateAroundRoundOneData() {
            return flyway -> {
                Flyway.configure()
                        .configuration(flyway.getConfiguration())
                        .target("5")
                        .load()
                        .migrate();
                writeRoundOneData(new JdbcTemplate(flyway.getConfiguration().getDataSource()));
                flyway.migrate();
            };
        }

        private static void writeRoundOneData(JdbcTemplate jdbc) {
            LocalDate today = LocalDate.now(INDIA);
            listing(jdbc, KORAMANGALA_HOME, "Bengaluru", "bengaluru-koramangala");
            listing(jdbc, SAKET_HOME, "New Delhi", "new-delhi-saket");
            listing(jdbc, INDIRANAGAR_HOME, "Bengaluru", "bengaluru-indiranagar");

            // Live today, keyed as round 1 keyed them.
            placement(jdbc, BENGALURU_FEATURED, KORAMANGALA_HOME, "BOOST_CITY_HOME", "CITY_HOME_FEATURED",
                    "bengaluru", 0, today.minusDays(2), today.plusDays(28));
            placement(jdbc, DELHI_FEATURED, SAKET_HOME, "BOOST_CITY_HOME", "CITY_HOME_FEATURED",
                    "new delhi", 0, today.minusDays(2), today.plusDays(28));
            placement(jdbc, INDIRANAGAR_TOP, INDIRANAGAR_HOME, "BOOST_LOCALITY", "LOCALITY_TOP",
                    "indiranagar", 1, today.minusDays(2), today.plusDays(28));
            // A Koramangala booking that has run its course, so the inventory
            // checks below start from an empty Koramangala.
            placement(jdbc, KORAMANGALA_TOP, KORAMANGALA_HOME, "BOOST_LOCALITY", "LOCALITY_TOP",
                    "bengaluru-koramangala", 0, today.minusDays(40), today.minusDays(10));

            // An order taken before the migration and paid after it.
            jdbc.update("""
                    INSERT INTO orders (id, user_id, package_id, property_id, city, list_price_paise, amount_paise,
                                        status, gateway, gateway_order_id)
                    SELECT ?, ?, id, ?, 'new delhi', price_paise, price_paise, 'CREATED', 'mock', ?
                    FROM packages WHERE code = 'BOOST_CITY_HOME'
                    """, UNPAID_ORDER, SELLER, SAKET_HOME, "order_" + UNPAID_ORDER);
        }

        private static void listing(JdbcTemplate jdbc, UUID id, String city, String localitySlug) {
            jdbc.update("""
                    INSERT INTO listing_ref (id, owner_id, status, title, city, state, locality_slug, source_version)
                    VALUES (?, ?, 'ACTIVE', 'A round-one home', ?, 'Somewhere', ?, 1)
                    """, id, SELLER, city, localitySlug);
        }

        private static void placement(JdbcTemplate jdbc, UUID id, UUID listing, String packageCode, String surface,
                String scopeKey, int slot, LocalDate startsOn, LocalDate endsOn) {
            jdbc.update("""
                    INSERT INTO placements (id, property_id, package_id, surface, scope_key, slot_index,
                                            starts_on, ends_on)
                    SELECT ?, ?, id, ?, ?, ?, ?, ? FROM packages WHERE code = ?
                    """, id, listing, surface, scopeKey, slot, startsOn, endsOn, packageCode);
        }
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MockPaymentGateway gateway;

    RestClient http;

    @BeforeEach
    void setUp() {
        http = RestClient.builder()
                .baseUrl("http://localhost:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> {
                })
                .build();
    }

    @Test
    void roundOnePlacementsSurviveWithSlugKeysAndTheCityHomeStillServes() {
        assertThat(scopeKey(BENGALURU_FEATURED)).isEqualTo("bengaluru");
        assertThat(scopeKey(KORAMANGALA_TOP)).isEqualTo("bengaluru-koramangala");
        assertThat(scopeKey(DELHI_FEATURED)).isEqualTo("new-delhi");
        // A locality key without its city gets the listing's global locality slug.
        assertThat(scopeKey(INDIRANAGAR_TOP)).isEqualTo("bengaluru-indiranagar");

        assertThat(jdbc.queryForObject("SELECT city_slug FROM listing_ref WHERE id = ?", String.class, SAKET_HOME))
                .isEqualTo("new-delhi");
        assertThat(jdbc.queryForObject("SELECT city FROM orders WHERE id = ?", String.class, UNPAID_ORDER))
                .isEqualTo("new-delhi");

        // The city home reads by slug, and a display name still finds the same partition.
        JsonNode bengaluru = live("CITY_HOME_FEATURED", "bengaluru");
        assertThat(bengaluru.path("scope").asString()).isEqualTo("bengaluru");
        assertThat(ids(bengaluru.path("listingIds"))).containsExactly(KORAMANGALA_HOME.toString());
        assertThat(ids(live("CITY_HOME_FEATURED", "new-delhi").path("listingIds")))
                .containsExactly(SAKET_HOME.toString());
        assertThat(ids(live("CITY_HOME_FEATURED", "New Delhi").path("listingIds")))
                .containsExactly(SAKET_HOME.toString());
        assertThat(ids(live("LOCALITY_TOP", "bengaluru-indiranagar").path("listingIds")))
                .containsExactly(INDIRANAGAR_HOME.toString());

        // The unpaid round-1 order books the slug key when it is paid.
        pay("order_" + UNPAID_ORDER);
        assertThat(jdbc.queryForList("SELECT scope_key FROM placements WHERE order_id = ?", String.class,
                UNPAID_ORDER)).isNotEmpty().allMatch("new-delhi"::equals);
    }

    @Test
    void liveReadNamesEachPlacement() {
        JsonNode live = live("CITY_HOME_FEATURED", "bengaluru");
        assertThat(live.path("takenOver").asBoolean()).isFalse();
        JsonNode placements = live.path("placements");
        assertThat(placements.size()).isEqualTo(1);
        JsonNode slot = placements.get(0);
        assertThat(slot.path("placementId").asString()).isEqualTo(BENGALURU_FEATURED.toString());
        assertThat(slot.path("listingId").asString()).isEqualTo(KORAMANGALA_HOME.toString());
        assertThat(slot.path("slotIndex").asInt()).isZero();
        assertThat(slot.path("endsOn").asString()).isEqualTo(LocalDate.now(INDIA).plusDays(28).toString());

        // A scoped surface asked without a scope answers empty, in the same shape.
        JsonNode none = http.get().uri("/internal/placements/live?surface=CITY_HOME_FEATURED")
                .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.service("search-service")))
                .retrieve().body(JsonNode.class);
        assertThat(none.path("listingIds").size()).isZero();
        assertThat(none.path("placements").isArray()).isTrue();
        assertThat(none.path("placements").size()).isZero();
    }

    @Test
    void koramangalaInventoryIsSoldByItsGlobalSlugTakenFromTheListing() {
        assertThat(freeSlots("bengaluru-koramangala")).isEqualTo(2);

        // Two Koramangala sellers: one restates its scope, one sends none. What
        // a client sending another scope gets (ignored, DEC-61) is tested in
        // BillingFlowIT.aCityPlacementMustBeForTheListingsOwnCity.
        UUID first = koramangalaListing();
        ResponseEntity<JsonNode> one = checkout(first, "Bengaluru-Koramangala");
        assertThat(one.getStatusCode().value()).as("%s", one.getBody()).isEqualTo(201);
        assertThat(orderScope(one.getBody())).isEqualTo("bengaluru-koramangala");
        pay(one.getBody().path("gatewayOrderId").asString());

        UUID second = koramangalaListing();
        ResponseEntity<JsonNode> two = checkout(second, null);
        assertThat(two.getStatusCode().value()).as("%s", two.getBody()).isEqualTo(201);
        pay(two.getBody().path("gatewayOrderId").asString());

        assertThat(jdbc.queryForList("""
                SELECT DISTINCT scope_key FROM placements WHERE property_id IN (?, ?) AND status = 'ACTIVE'
                """, String.class, first, second)).containsExactly("bengaluru-koramangala");
        assertThat(freeSlots("bengaluru-koramangala")).isZero();
        // The neighbouring locality's inventory is its own.
        assertThat(freeSlots("bengaluru-indiranagar")).isEqualTo(1);

        // The third Koramangala boost has nowhere to go.
        ResponseEntity<JsonNode> third = checkout(koramangalaListing(), null);
        assertThat(third.getStatusCode().value()).isEqualTo(409);
        assertThat(third.getBody().path("code").asString()).isEqualTo("sold_out");

        JsonNode live = live("LOCALITY_TOP", "bengaluru-koramangala");
        assertThat(ids(live.path("listingIds"))).containsExactlyInAnyOrder(first.toString(), second.toString());
        assertThat(live.path("placements").size()).isEqualTo(2);
        assertThat(StreamSupport.stream(live.path("placements").spliterator(), false)
                .map(p -> p.path("placementId").asString())).allMatch(id -> !id.isBlank()).doesNotHaveDuplicates();
    }

    // -- helpers ---------------------------------------------------------------

    private String scopeKey(UUID placement) {
        return jdbc.queryForObject("SELECT scope_key FROM placements WHERE id = ?", String.class, placement);
    }

    private String orderScope(JsonNode checkout) {
        return jdbc.queryForObject("SELECT city FROM orders WHERE id = ?", String.class,
                UUID.fromString(checkout.path("orderId").asString()));
    }

    /** An ACTIVE Koramangala listing of a new seller, as the replica holds it before BE1-02 (no city slug). */
    private UUID koramangalaListing() {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO listing_ref (id, owner_id, status, title, city, state, locality_slug, source_version)
                VALUES (?, ?, 'ACTIVE', 'A Koramangala home', 'Bengaluru', 'Karnataka', 'bengaluru-koramangala', 1)
                """, id, id);
        return id;
    }

    /** Checkout by the listing's owner (the listing id doubles as its owner id). */
    private ResponseEntity<JsonNode> checkout(UUID listing, String clientScope) {
        Map<String, Object> body = clientScope == null
                ? Map.of("packageCode", "BOOST_LOCALITY", "propertyId", listing.toString())
                : Map.of("packageCode", "BOOST_LOCALITY", "propertyId", listing.toString(), "city", clientScope);
        return http.post().uri("/api/v1/checkout")
                .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.user(listing, Role.OWNER)))
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve().toEntity(JsonNode.class);
    }

    private void pay(String gatewayOrderId) {
        String body = """
                {"id":"evt_%s","event":"payment.captured","payload":{"payment":{"entity":\
                {"id":"pay_%s","order_id":"%s"}}}}"""
                .formatted(UUID.randomUUID(), UUID.randomUUID().toString().substring(0, 12), gatewayOrderId);
        ResponseEntity<JsonNode> response = http.post().uri("/api/v1/payments/webhook")
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Nivas-Signature", gateway.signForTesting(body))
                .body(body)
                .retrieve().toEntity(JsonNode.class);
        assertThat(response.getStatusCode().value()).as("webhook: %s", response.getBody()).isEqualTo(200);
        assertThat(response.getBody().path("fulfilled").asBoolean()).as("fulfilled").isTrue();
    }

    private int freeSlots(String scope) {
        JsonNode packages = http.get().uri("/api/v1/packages?scope={scope}", scope).retrieve().body(JsonNode.class);
        return StreamSupport.stream(packages.spliterator(), false)
                .filter(p -> "BOOST_LOCALITY".equals(p.path("code").asString()))
                .findFirst()
                .orElseThrow()
                .path("freeSlots").path("LOCALITY_TOP").asInt(-1);
    }

    private JsonNode live(String surface, String scope) {
        ResponseEntity<JsonNode> response = http.get()
                .uri("/internal/placements/live?surface={surface}&scope={scope}", surface, scope)
                .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.service("search-service")))
                .retrieve().toEntity(JsonNode.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        return response.getBody();
    }

    private static List<String> ids(JsonNode array) {
        return StreamSupport.stream(array.spliterator(), false).map(JsonNode::asString).toList();
    }
}
