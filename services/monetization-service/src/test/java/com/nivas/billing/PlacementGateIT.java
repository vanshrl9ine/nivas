package com.nivas.billing;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.StreamSupport;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.client.RestClient;

import com.nivas.billing.gateway.MockPaymentGateway;
import com.nivas.contracts.identity.Role;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;

import tools.jackson.databind.JsonNode;

/**
 * The surface delivery gate (PL-10) and the paid-plans switch (DEC-04), BE2-13.
 *
 * <p>The outer class runs with the production defaults for the gate (only the
 * city and national home surfaces live) and paid plans on, the same context
 * {@link BillingFlowIT} uses. Each nested class changes one thing and gets its
 * own application context, closed after it so its containers do not linger.
 *
 * <p>Listings are written straight into the {@code listing_ref} replica: the
 * gate does not care how a listing got there, and it keeps this test
 * independent of the listing event's shape.
 */
@RequiresDocker
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({ Containers.Postgres.class, Containers.Kafka.class })
class PlacementGateIT {

    /** The five packages whose surfaces were not delivered before round 2. */
    static final List<String> FIVE_BOOSTS =
            List.of("BOOST_SEARCH", "BOOST_LOCALITY", "CONQUEST", "SEARCH_SPOTLIGHT", "ALERT_SPONSOR");

    static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    Api api;

    @BeforeEach
    void setUp() {
        api = new Api(port, jdbc);
    }

    // -- the default list (UAT-139) ------------------------------------------

    @Test
    void byDefaultTheFiveUndeliveredBoostsAreNeitherListedNorSold() {
        Set<String> listed = api.listedCodes();
        assertThat(listed).doesNotContainAnyElementsOf(FIVE_BOOSTS);
        assertThat(listed).contains("FREE_LISTING", "LISTING_5", "LISTING_25", "BOOST_CITY_HOME",
                "AUDIENCE_MAXIMIZER");

        UUID seller = UUID.randomUUID();
        UUID listing = api.activeListing(seller, "Gatepur-" + api.suffix());
        for (String code : FIVE_BOOSTS) {
            ResponseEntity<JsonNode> refused = api.checkout(seller, code, listing);
            assertThat(refused.getStatusCode().value()).as("%s checkout", code).isEqualTo(409);
            assertThat(refused.getBody().path("code").asString()).as("%s code", code)
                    .isEqualTo("package_unavailable");
        }
        // Nothing was left behind for a refused checkout.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM orders WHERE user_id = ?", Long.class, seller))
                .isZero();

        // What is on sale can still be bought.
        assertThat(api.checkout(seller, "BOOST_CITY_HOME", listing).getStatusCode().value()).isEqualTo(201);
        assertThat(api.checkout(seller, "LISTING_5", null).getStatusCode().value()).isEqualTo(201);
    }

    @Test
    void aGatedPackageIsRefusedEvenForAListingTheCallerDoesNotOwn() {
        // The gate answers before ownership: a package that is not for sale is
        // not for sale to anyone.
        UUID listing = api.activeListing(UUID.randomUUID(), "Gatepur-" + api.suffix());
        ResponseEntity<JsonNode> refused = api.checkout(UUID.randomUUID(), "BOOST_SEARCH", listing);
        assertThat(refused.getStatusCode().value()).isEqualTo(409);
        assertThat(refused.getBody().path("code").asString()).isEqualTo("package_unavailable");
    }

    @Test
    void anAlreadyPaidPlacementOnAGatedSurfaceKeepsServing() {
        // Serving ignores the gate: a placement bought while its surface was on
        // sale (or set up for UAT before it goes on sale) is still live.
        String city = "Servepur-" + api.suffix();
        UUID listing = api.activeListing(UUID.randomUUID(), city);
        api.placement(listing, "BOOST_SEARCH", "SEARCH_TOP", city.toLowerCase());

        JsonNode live = api.internalLive("SEARCH_TOP", city);
        assertThat(live.path("listingIds").toString()).contains(listing.toString());

        UUID national = api.activeListing(UUID.randomUUID(), "Alertpur-" + api.suffix());
        api.placement(national, "ALERT_SPONSOR", "ALERT_EMAIL", "");
        assertThat(api.internalLive("ALERT_EMAIL", null).path("listingIds").toString())
                .contains(national.toString());
    }

    // -- adding a surface (UAT-140) --------------------------------------------

    @Nested
    @DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
    @TestPropertySource(properties = {
            "nivas.placements.surfaces-live=CITY_HOME_HERO,CITY_HOME_FEATURED,NATIONAL_HOME_HERO,SEARCH_TOP,ALERT_EMAIL",
            "nivas.placements.email-provider=logging" })
    class WithSearchTopLiveAndEmailOnlyLogged {

        @LocalServerPort
        int nestedPort;

        @Autowired
        JdbcTemplate nestedJdbc;

        Api nested;

        @BeforeEach
        void setUpNested() {
            nested = new Api(nestedPort, nestedJdbc);
        }

        @Test
        void boostSearchAndOnlyItGoesOnSale() {
            Set<String> listed = nested.listedCodes();
            assertThat(FIVE_BOOSTS.stream().filter(listed::contains).toList()).containsExactly("BOOST_SEARCH");
            assertThat(listed).contains("BOOST_CITY_HOME", "AUDIENCE_MAXIMIZER", "LISTING_5");

            UUID seller = UUID.randomUUID();
            UUID listing = nested.activeListing(seller, "Toppur-" + nested.suffix());
            assertThat(nested.checkout(seller, "BOOST_SEARCH", listing).getStatusCode().value()).isEqualTo(201);

            for (String code : List.of("BOOST_LOCALITY", "CONQUEST", "SEARCH_SPOTLIGHT", "ALERT_SPONSOR")) {
                ResponseEntity<JsonNode> refused = nested.checkout(seller, code, listing);
                assertThat(refused.getStatusCode().value()).as("%s checkout", code).isEqualTo(409);
                assertThat(refused.getBody().path("code").asString()).isEqualTo("package_unavailable");
            }
        }
    }

    @Nested
    @DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
    @TestPropertySource(properties = {
            "nivas.placements.surfaces-live=CITY_HOME_HERO, CITY_HOME_FEATURED, NATIONAL_HOME_HERO, alert_email",
            "nivas.placements.email-provider=smtp" })
    class WithAlertEmailLiveAndRealEmail {

        @LocalServerPort
        int nestedPort;

        @Autowired
        JdbcTemplate nestedJdbc;

        @Autowired
        MockPaymentGateway gateway;

        Api nested;

        @BeforeEach
        void setUpNested() {
            nested = new Api(nestedPort, nestedJdbc);
        }

        @Test
        void alertSponsorshipGoesOnSaleOnceEmailReallySends() {
            Set<String> listed = nested.listedCodes();
            assertThat(FIVE_BOOSTS.stream().filter(listed::contains).toList()).containsExactly("ALERT_SPONSOR");

            UUID seller = UUID.randomUUID();
            UUID listing = nested.activeListing(seller, "Mailpur-" + nested.suffix());
            ResponseEntity<JsonNode> checkout = nested.checkout(seller, "ALERT_SPONSOR", listing);
            assertThat(checkout.getStatusCode().value()).as("%s", checkout.getBody()).isEqualTo(201);

            // And it is fulfilled like any other boost.
            String body = """
                    {"id":"evt_%s","event":"payment.captured","payload":{"payment":{"entity":\
                    {"id":"pay_%s","order_id":"%s"}}}}"""
                    .formatted(UUID.randomUUID(), nested.suffix(), checkout.getBody().path("gatewayOrderId").asString());
            JsonNode paid = nested.http.post().uri("/api/v1/payments/webhook").contentType(MediaType.APPLICATION_JSON)
                    .header("X-Nivas-Signature", gateway.signForTesting(body)).body(body)
                    .retrieve().toEntity(JsonNode.class).getBody();
            assertThat(paid.path("fulfilled").asBoolean()).isTrue();
            assertThat(nested.internalLive("ALERT_EMAIL", null).path("listingIds").toString())
                    .contains(listing.toString());
        }
    }

    // -- the paid-plans switch (UAT-178 API) -------------------------------------

    @Nested
    @DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
    @TestPropertySource(properties = "nivas.payments.paid-plans-enabled=false")
    class WithPaidPlansOff {

        @LocalServerPort
        int nestedPort;

        @Autowired
        JdbcTemplate nestedJdbc;

        Api nested;

        @BeforeEach
        void setUpNested() {
            nested = new Api(nestedPort, nestedJdbc);
        }

        @Test
        void pricedCheckoutIsRefusedAndTheFreePlanStillWorks() {
            UUID seller = UUID.randomUUID();
            UUID listing = nested.activeListing(seller, "Freepur-" + nested.suffix());

            for (String code : List.of("LISTING_5", "LISTING_25", "BOOST_CITY_HOME", "AUDIENCE_MAXIMIZER")) {
                ResponseEntity<JsonNode> refused = nested.checkout(seller, code,
                        code.startsWith("LISTING") ? null : listing);
                assertThat(refused.getStatusCode().value()).as("%s checkout", code).isEqualTo(409);
                assertThat(refused.getBody().path("code").asString()).as("%s code", code)
                        .isEqualTo("paid_plans_disabled");
            }
            // A gated package is still reported as gated, not as "coming soon".
            assertThat(nested.checkout(seller, "BOOST_SEARCH", listing).getBody().path("code").asString())
                    .isEqualTo("package_unavailable");
            assertThat(nestedJdbc.queryForObject("SELECT count(*) FROM orders WHERE user_id = ?", Long.class,
                    seller)).isZero();

            // The pricing page still lists what is on sale, so it can say "coming soon".
            assertThat(nested.listedCodes()).contains("FREE_LISTING", "LISTING_5", "BOOST_CITY_HOME");

            // The free plan needs no checkout and is still granted.
            ResponseEntity<JsonNode> entitlements = nested.get("/api/v1/me/entitlements", seller);
            assertThat(entitlements.getStatusCode().value()).isEqualTo(200);
            assertThat(entitlements.getBody().path("packageCode").asString()).isEqualTo("FREE_LISTING");
            assertThat(entitlements.getBody().path("listingsAllowed").asInt()).isEqualTo(1);
        }
    }

    // -- helpers -------------------------------------------------------------------

    /** HTTP and fixture helpers bound to one application context. */
    static final class Api {

        final RestClient http;
        final JdbcTemplate jdbc;

        Api(int port, JdbcTemplate jdbc) {
            this.jdbc = jdbc;
            this.http = RestClient.builder()
                    .baseUrl("http://localhost:" + port)
                    // Status codes are asserted, not thrown.
                    .defaultStatusHandler(status -> true, (request, response) -> {
                    })
                    .build();
        }

        String suffix() {
            return UUID.randomUUID().toString().substring(0, 8);
        }

        Set<String> listedCodes() {
            ResponseEntity<JsonNode> response = http.get().uri("/api/v1/packages").retrieve().toEntity(JsonNode.class);
            assertThat(response.getStatusCode().value()).isEqualTo(200);
            return StreamSupport.stream(response.getBody().spliterator(), false)
                    .map(p -> p.path("code").asString())
                    .collect(java.util.stream.Collectors.toSet());
        }

        ResponseEntity<JsonNode> checkout(UUID user, String packageCode, UUID listing) {
            Map<String, Object> body = listing == null
                    ? Map.of("packageCode", packageCode)
                    : Map.of("packageCode", packageCode, "propertyId", listing.toString());
            return http.post().uri("/api/v1/checkout")
                    .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.user(user, Role.OWNER)))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve().toEntity(JsonNode.class);
        }

        ResponseEntity<JsonNode> get(String path, UUID user) {
            return http.get().uri(path)
                    .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.user(user, Role.OWNER)))
                    .retrieve().toEntity(JsonNode.class);
        }

        JsonNode internalLive(String surface, String scope) {
            ResponseEntity<JsonNode> response = http.get().uri(b -> {
                b.path("/internal/placements/live").queryParam("surface", surface);
                if (scope != null) {
                    b.queryParam("scope", scope);
                }
                return b.build();
            })
                    .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.service("search-service")))
                    .retrieve().toEntity(JsonNode.class);
            assertThat(response.getStatusCode().value()).isEqualTo(200);
            return response.getBody();
        }

        /** An ACTIVE listing in the replica, with a locality so locality packages have a scope. */
        UUID activeListing(UUID owner, String city) {
            UUID id = UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO listing_ref (id, owner_id, status, title, city, state, locality_slug, source_version)
                    VALUES (?, ?, 'ACTIVE', 'A gate test home', ?, 'Karnataka', ?, 1)
                    """, id, owner, city, city.toLowerCase() + "-centre");
            return id;
        }

        /** A placement as a paid order would have booked it, running from today. */
        void placement(UUID listing, String packageCode, String surface, String scopeKey) {
            LocalDate today = LocalDate.now(INDIA);
            jdbc.update("""
                    INSERT INTO placements (property_id, package_id, surface, scope_key, slot_index, starts_on, ends_on)
                    SELECT ?, id, ?, ?, 0, ?, ? FROM packages WHERE code = ?
                    """, listing, surface, scopeKey, today, today.plusDays(30), packageCode);
        }
    }
}
