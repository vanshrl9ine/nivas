package com.nivas.placement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.StreamSupport;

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
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.client.RestClient;

import com.nivas.billing.gateway.MockPaymentGateway;
import com.nivas.common.Slugs;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.identity.Role;
import com.nivas.contracts.listing.ListingType;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.contracts.listing.PropertyType;
import com.nivas.contracts.listing.SellerType;
import com.nivas.messaging.EventCodec;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;

import tools.jackson.databind.JsonNode;

/**
 * Boost preview, eligibility, move and end, BE2-20 (§3.14; F-09; UAT-169,
 * UAT-170, UAT-171). Search top and locality top are on sale here; each test
 * has its own made-up cities, so inventory never leaks between tests.
 */
@RequiresDocker
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import({ Containers.Postgres.class, Containers.Kafka.class })
@TestPropertySource(properties = "nivas.placements.surfaces-live="
        + "CITY_HOME_HERO,CITY_HOME_FEATURED,NATIONAL_HOME_HERO,SEARCH_TOP,LOCALITY_TOP")
class BoostManagementIT {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MockPaymentGateway gateway;

    @Autowired
    KafkaTemplate<String, String> kafka;

    @Autowired
    EventCodec codec;

    RestClient http;
    UUID seller;
    String city;
    String citySlug;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> { })
                .build();
        seller = UUID.randomUUID();
        city = "Boostpur " + UUID.randomUUID().toString().substring(0, 8);
        citySlug = Slugs.slugify(city);
    }

    // -- preview and eligibility (UAT-169) -------------------------------------------

    @Test
    void thePricingPageForAListingSaysWhereItWouldAppearAndWhetherItCan() {
        Home live = listing(h -> { });
        Home draft = listing(h -> h.status = PropertyStatus.DRAFT);
        Home sold = listing(h -> h.status = PropertyStatus.SOLD);
        Home someoneElses = listing(h -> h.owner = UUID.randomUUID());
        // One of the three search-top slots in this city is already taken.
        Home rival = listing(h -> h.owner = UUID.randomUUID());
        pay(buy(rival.owner, rival, "BOOST_SEARCH"));

        JsonNode packages = packages(live.id, seller);
        JsonNode search = byCode(packages, "BOOST_SEARCH");
        assertThat(search.path("eligible").asBoolean()).isTrue();
        assertThat(search.path("ineligibleReason").isNull()).isTrue();
        JsonNode preview = search.path("preview").get(0);
        assertThat(preview.path("surface").asString()).isEqualTo("SEARCH_TOP");
        assertThat(preview.path("scopeKey").asString()).isEqualTo(citySlug);
        assertThat(preview.path("scopeName").asString()).isEqualTo(city);
        assertThat(preview.path("capacity").asInt()).isEqualTo(3);
        assertThat(preview.path("freeSlots").asInt()).isEqualTo(2);
        assertThat(preview.path("text").asString())
                .isEqualTo("Your 2 BHK in Koramangala will appear at the top of rent searches in " + city
                        + " that match it. 2 of 3 free in " + city + ".");
        JsonNode locality = byCode(packages, "BOOST_LOCALITY").path("preview").get(0);
        assertThat(locality.path("scopeKey").asString()).isEqualTo(live.localitySlug());
        assertThat(locality.path("scopeName").asString()).isEqualTo("Koramangala, " + city);
        // A listing pack promotes no listing: always eligible, no preview.
        assertThat(byCode(packages, "LISTING_5").path("eligible").asBoolean()).isTrue();
        assertThat(byCode(packages, "LISTING_5").has("preview")).isFalse();

        assertThat(byCode(packages(draft.id, seller), "BOOST_SEARCH").path("ineligibleReason").asString())
                .isEqualTo("listing_not_active");
        assertThat(byCode(packages(sold.id, seller), "BOOST_SEARCH").path("ineligibleReason").asString())
                .isEqualTo("listing_not_active");
        assertThat(byCode(packages(someoneElses.id, seller), "BOOST_SEARCH").path("ineligibleReason").asString())
                .isEqualTo("not_your_listing");
        assertThat(http.get().uri("/api/v1/packages?listingId=" + live.id).retrieve().toBodilessEntity()
                .getStatusCode().value()).as("a listing preview needs a signed-in caller").isEqualTo(401);

        // Checkout refuses what the preview calls ineligible.
        for (Home refused : List.of(draft, sold, someoneElses)) {
            ResponseEntity<JsonNode> response = checkout(seller, refused, "BOOST_SEARCH");
            assertThat(response.getStatusCode().value()).isEqualTo(400);
            assertThat(response.getBody().path("code").asString()).isEqualTo("listing_not_eligible");
        }

        // Sold out once the other two slots go.
        for (int i = 0; i < 2; i++) {
            Home other = listing(h -> h.owner = UUID.randomUUID());
            pay(buy(other.owner, other, "BOOST_SEARCH"));
        }
        JsonNode soldOut = byCode(packages(live.id, seller), "BOOST_SEARCH");
        assertThat(soldOut.path("eligible").asBoolean()).isFalse();
        assertThat(soldOut.path("ineligibleReason").asString()).isEqualTo("sold_out");
        assertThat(soldOut.path("preview").get(0).path("text").asString()).endsWith("0 of 3 free in " + city + ".");
    }

    // -- move (UAT-170) --------------------------------------------------------------

    @Test
    void aBoostMovesToAnotherLiveListingInItsScopeAndKeepsItsEndDate() {
        Home p1 = listing(h -> { });
        Home p2 = listing(h -> h.bedrooms = 3);
        String orderId = pay(buy(seller, p1, "BOOST_SEARCH"));
        UUID placement = placementsOf(orderId).getFirst();
        LocalDate endsOn = jdbc.queryForObject("SELECT ends_on FROM placements WHERE id = ?", LocalDate.class,
                placement);
        assertThat(servedOnSearchTop()).containsExactly(p1.id.toString());

        ResponseEntity<JsonNode> moved = move(placement, p2.id, seller);
        assertThat(moved.getStatusCode().value()).as("%s", moved.getBody()).isEqualTo(200);
        JsonNode body = moved.getBody();
        assertThat(body.path("listingId").asString()).isEqualTo(p2.id.toString());
        assertThat(body.path("surface").asString()).isEqualTo("SEARCH_TOP");
        assertThat(body.path("scopeKey").asString()).isEqualTo(citySlug);
        assertThat(body.path("status").asString()).isEqualTo("LIVE");
        assertThat(body.path("endsOn").asString()).isEqualTo(endsOn.toString());
        assertThat(body.path("startsOn").asString()).isEqualTo(LocalDate.now(IST).toString());
        assertThat(body.path("movedFrom").asString()).isEqualTo(placement.toString());

        // Monetization serves P2 at once, P1 no more; search's 30 s cache makes that within 60 s.
        assertThat(servedOnSearchTop()).containsExactly(p2.id.toString());

        // The order page shows both: the original MOVED, the continuation LIVE.
        JsonNode order = get("/api/v1/orders/" + orderId, seller).getBody();
        List<String> statuses = new ArrayList<>();
        order.path("placements").forEach(p -> statuses.add(p.path("listingId").asString() + ":"
                + p.path("status").asString()));
        assertThat(statuses).containsExactlyInAnyOrder(p1.id + ":MOVED", p2.id + ":LIVE");

        // It can move on again, back to P1.
        UUID continuation = UUID.fromString(body.path("placementId").asString());
        assertThat(move(placement, p1.id, seller).getBody().path("code").asString())
                .as("the moved-away row no longer runs").isEqualTo("placement_not_active");
        assertThat(move(continuation, p1.id, seller).getStatusCode().value()).isEqualTo(200);
        assertThat(servedOnSearchTop()).containsExactly(p1.id.toString());
    }

    @Test
    void aMoveStaysInTheScopeItWasBoughtForAndOnTheBuyersOwnLiveListings() {
        Home p1 = listing(h -> { });
        Home inPune = listing(h -> h.city = "Pune " + UUID.randomUUID().toString().substring(0, 8));
        Home otherLocality = listing(h -> h.locality = "Indiranagar");
        Home draft = listing(h -> h.status = PropertyStatus.DRAFT);
        Home someoneElses = listing(h -> h.owner = UUID.randomUUID());
        Home alreadyBoosted = listing(h -> { });
        pay(buy(seller, alreadyBoosted, "BOOST_SEARCH"));

        UUID search = placementsOf(pay(buy(seller, p1, "BOOST_SEARCH"))).getFirst();
        UUID locality = placementsOf(pay(buy(seller, p1, "BOOST_LOCALITY"))).getFirst();

        assertCode(move(search, inPune.id, seller), 409, "scope_mismatch");
        assertCode(move(locality, otherLocality.id, seller), 409, "scope_mismatch");
        assertCode(move(search, draft.id, seller), 400, "listing_not_eligible");
        assertThat(move(search, someoneElses.id, seller).getStatusCode().value()).isEqualTo(404);
        assertCode(move(search, alreadyBoosted.id, seller), 409, "already_promoted");
        assertCode(move(search, p1.id, seller), 409, "already_promoted");
        // Somebody else's placement: not found, whatever the target.
        assertThat(move(search, p1.id, UUID.randomUUID()).getStatusCode().value()).isEqualTo(404);
        assertThat(move(UUID.randomUUID(), p1.id, seller).getStatusCode().value()).isEqualTo(404);
        // A city boost moves to any locality of the same city.
        assertThat(move(search, otherLocality.id, seller).getStatusCode().value()).isEqualTo(200);
        assertThat(http.post().uri("/api/v1/placements/" + search + "/move")
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("targetListingId", p1.id.toString()))
                .retrieve().toBodilessEntity().getStatusCode().value()).as("signed-in only").isEqualTo(401);
    }

    // -- end (UAT-171) ---------------------------------------------------------------

    @Test
    void endingABoostFreesTheSlotAndCreditsTheDaysNotRun() {
        Home p1 = listing(h -> { });
        Home p2 = listing(h -> h.bedrooms = 1);
        String orderId = pay(buy(seller, p1, "BOOST_SEARCH"));
        UUID placement = placementsOf(orderId).getFirst();
        // Moved first: the credit is still a share of what the order paid for 30 days.
        UUID continuation = UUID.fromString(move(placement, p2.id, seller).getBody().path("placementId").asString());

        assertThat(http.post().uri("/api/v1/placements/" + continuation + "/end")
                .header(HttpHeaders.AUTHORIZATION, bearer(UUID.randomUUID())).retrieve().toBodilessEntity()
                .getStatusCode().value()).isEqualTo(404);

        ResponseEntity<JsonNode> ended = http.post().uri("/api/v1/placements/" + continuation + "/end")
                .header(HttpHeaders.AUTHORIZATION, bearer(seller)).retrieve().toEntity(JsonNode.class);
        assertThat(ended.getStatusCode().value()).as("%s", ended.getBody()).isEqualTo(200);
        JsonNode body = ended.getBody();
        assertThat(body.path("placement").path("status").asString()).isEqualTo("RELEASED");
        JsonNode note = body.path("creditNote");
        assertThat(note.path("number").asString()).contains("CN/");
        assertThat(note.path("reason").asString()).isEqualTo("OWNER_ENDED");
        assertThat(note.path("daysBooked").asInt()).isEqualTo(30);
        assertThat(note.path("daysUnused").asInt()).isEqualTo(30);
        // ₹499 for 30 days, all 30 unused: the whole amount back.
        assertThat(note.path("totalPaise").asLong()).isEqualTo(49_900);
        // Contract §3.14: the amount in rupees, as the web shows it (W3-QA2-BE2-1).
        assertThat(note.path("amount").decimalValue()).isEqualByComparingTo("499.00");

        assertThat(servedOnSearchTop()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM credit_notes WHERE order_id = ?::uuid", Long.class,
                orderId)).isEqualTo(1);
        assertCode(http.post().uri("/api/v1/placements/" + continuation + "/end")
                .header(HttpHeaders.AUTHORIZATION, bearer(seller)).retrieve().toEntity(JsonNode.class), 409,
                "placement_not_active");
        JsonNode order = get("/api/v1/orders/" + orderId, seller).getBody();
        assertThat(order.path("creditNotes").size()).isEqualTo(1);
    }

    // -- fixture ---------------------------------------------------------------------

    final class Home {
        UUID id = UUID.randomUUID();
        UUID owner = seller;
        PropertyStatus status = PropertyStatus.ACTIVE;
        String city = BoostManagementIT.this.city;
        String locality = "Koramangala";
        short bedrooms = 2;

        String localitySlug() {
            return Slugs.slugify(city) + "-" + Slugs.slugify(locality);
        }
    }

    private Home listing(java.util.function.Consumer<Home> change) {
        Home home = new Home();
        change.accept(home);
        Instant now = Instant.now();
        String slug = Slugs.slugify(home.city);
        ListingSnapshot snapshot = new ListingSnapshot(home.id, 1, home.owner, home.status, "A test home", null,
                ListingType.RENT, PropertyType.APARTMENT, null, null, null, null, List.of(), home.bedrooms, null,
                null, null, null, null, null, null, new BigDecimal("40000"), null, null, null, null, false,
                UUID.nameUUIDFromBytes(home.localitySlug().getBytes()), home.localitySlug(), home.locality,
                home.city, "Karnataka", null, null, null, null, null, false, 0, 0, null, 0, null, now, null, now,
                now, "b00st" + home.id.toString().substring(0, 3), null, slug, Slugs.slugify(home.locality),
                SellerType.OWNER, null, null, false);
        kafka.send(Topics.LISTING, home.id.toString(),
                codec.write(codec.envelope(EventTypes.LISTING_CHANGED, home.id.toString(), 1, snapshot))).join();
        await().atMost(Duration.ofSeconds(30)).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM listing_ref WHERE id = ?", Long.class, home.id) == 1);
        return home;
    }

    private ResponseEntity<JsonNode> checkout(UUID buyer, Home home, String packageCode) {
        return http.post().uri("/api/v1/checkout")
                .header(HttpHeaders.AUTHORIZATION, bearer(buyer))
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("packageCode", packageCode, "listingId", home.id.toString()))
                .retrieve().toEntity(JsonNode.class);
    }

    private JsonNode buy(UUID buyer, Home home, String packageCode) {
        ResponseEntity<JsonNode> response = checkout(buyer, home, packageCode);
        assertThat(response.getStatusCode().value()).as("%s", response.getBody()).isEqualTo(201);
        return response.getBody();
    }

    /** Pays a checkout through the mock gateway's webhook; returns the order id. */
    private String pay(JsonNode checkout) {
        String body = """
                {"id":"%s","event":"payment.captured","payload":{"payment":{"entity":\
                {"id":"pay_%s","order_id":"%s"}}}}"""
                .formatted("evt_" + UUID.randomUUID(), UUID.randomUUID().toString().substring(0, 12),
                        checkout.path("gatewayOrderId").asString());
        ResponseEntity<JsonNode> paid = http.post().uri("/api/v1/payments/webhook")
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Nivas-Signature", gateway.signForTesting(body))
                .body(body).retrieve().toEntity(JsonNode.class);
        assertThat(paid.getBody().path("fulfilled").asBoolean()).as("%s", paid.getBody()).isTrue();
        return checkout.path("orderId").asString();
    }

    private List<UUID> placementsOf(String orderId) {
        return jdbc.queryForList("SELECT id FROM placements WHERE order_id = ?::uuid AND moved_from IS NULL "
                + "ORDER BY surface, slot_index", UUID.class, orderId);
    }

    private ResponseEntity<JsonNode> move(UUID placement, UUID target, UUID caller) {
        return http.post().uri("/api/v1/placements/" + placement + "/move")
                .header(HttpHeaders.AUTHORIZATION, bearer(caller))
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("targetListingId", target.toString()))
                .retrieve().toEntity(JsonNode.class);
    }

    private JsonNode packages(UUID listingId, UUID caller) {
        ResponseEntity<JsonNode> response = get("/api/v1/packages?listingId=" + listingId, caller);
        assertThat(response.getStatusCode().value()).as("%s", response.getBody()).isEqualTo(200);
        return response.getBody();
    }

    private static JsonNode byCode(JsonNode packages, String code) {
        return StreamSupport.stream(packages.spliterator(), false)
                .filter(p -> code.equals(p.path("code").asString())).findFirst()
                .orElseThrow(() -> new AssertionError(code + " is not on sale: " + packages));
    }

    /** What monetization answers search for this city's search top today. */
    private List<String> servedOnSearchTop() {
        JsonNode live = http.get().uri("/internal/placements/live?surface=SEARCH_TOP&scope=" + citySlug)
                .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.service("search-service")))
                .retrieve().body(JsonNode.class);
        List<String> ids = new ArrayList<>();
        live.path("listingIds").forEach(id -> ids.add(id.asString()));
        return ids;
    }

    private ResponseEntity<JsonNode> get(String path, UUID caller) {
        return http.get().uri(path).header(HttpHeaders.AUTHORIZATION, bearer(caller)).retrieve()
                .toEntity(JsonNode.class);
    }

    private static void assertCode(ResponseEntity<JsonNode> response, int status, String code) {
        assertThat(response.getStatusCode().value()).as("%s", response.getBody()).isEqualTo(status);
        assertThat(response.getBody().path("code").asString()).isEqualTo(code);
    }

    private static String bearer(UUID user) {
        return TestTokens.bearer(TestTokens.user(user, Role.OWNER));
    }
}
