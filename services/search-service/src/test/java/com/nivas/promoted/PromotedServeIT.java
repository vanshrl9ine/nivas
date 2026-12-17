package com.nivas.promoted;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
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
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriBuilder;

import com.nivas.common.SignedTokens;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.listing.Furnishing;
import com.nivas.contracts.listing.ListingType;
import com.nivas.contracts.listing.PossessionStatus;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.contracts.listing.PropertyType;
import com.nivas.contracts.listing.SellerType;
import com.nivas.messaging.EventCodec;
import com.nivas.placement.PlacementClient;
import com.nivas.placement.PlacementClient.LivePlacement;
import com.nivas.placement.PlacementClient.LivePlacements;
import com.nivas.places.PlacesClient;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;

import tools.jackson.databind.JsonNode;

/**
 * Promoted serving, BE2-15 (§3.10; PL-1…PL-7, F-06; UAT-142…147, 155, 159, 161).
 *
 * <p>Monetization is replaced by a mock {@link PlacementClient} whose live
 * placements each test sets; listings go through the real pipeline (Kafka →
 * Elasticsearch), so matching is exactly what production does. The class runs
 * in the same application context as {@code SearchPipelineIT} (same
 * properties, imports and mock), so the containers start once.
 *
 * <p>Each test uses its own made-up city, so listings never leak between tests.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = { "nivas.rate-limit.search.permits=100000",
                "nivas.search.sitemap-bucket-page-size=2" })
@Import({ Containers.Elasticsearch.class, Containers.Kafka.class, Containers.Redis.class })
@ActiveProfiles("test")
@RequiresDocker
class PromotedServeIT {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    @MockitoBean
    PlacementClient placements;

    @Autowired
    PlacementInventory inventory;

    @Autowired
    KafkaTemplate<String, String> kafka;

    @Autowired
    EventCodec codec;

    @Autowired
    SignedTokens signedTokens;

    @Autowired
    PlacesClient places;

    @LocalServerPort
    int port;

    RestClient http;

    /** What monetization says is live, by "SURFACE|scope". */
    final Map<String, List<LivePlacement>> live = new ConcurrentHashMap<>();
    final AtomicLong monetizationDelayMillis = new AtomicLong();

    String city;
    String koramangala;
    String indiranagar;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> {
                })
                .build();
        inventory.clear();
        live.clear();
        monetizationDelayMillis.set(0);
        when(placements.liveWithin(anyString(), any())).thenAnswer(call -> {
            long delay = monetizationDelayMillis.get();
            if (delay > 0) {
                Thread.sleep(delay);
            }
            String surface = call.getArgument(0);
            String scope = call.getArgument(1);
            return new LivePlacements(surface, scope, List.of(),
                    live.getOrDefault(surface + "|" + (scope == null ? "" : scope), List.of()), false);
        });
        when(placements.live(anyString(), any())).thenAnswer(call -> new LivePlacements(call.getArgument(0),
                call.getArgument(1), List.of(), false));

        city = "promoville" + ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999);
        koramangala = city + "-koramangala";
        indiranagar = city + "-indiranagar";
        registerLocalities(city, koramangala, indiranagar);
    }

    // -- PL-1 (UAT-142) ------------------------------------------------------------

    @Test
    void listingsThatAreNotLiveAreNeverServedAndAClosedOneLeavesAtOnce() {
        Home p1 = home();
        Home sold = home(h -> h.status = PropertyStatus.SOLD);
        Home archived = home(h -> h.status = PropertyStatus.ARCHIVED);
        Home pending = home(h -> h.status = PropertyStatus.PENDING_REVIEW);
        index(p1, sold, archived, pending);
        place("SEARCH_TOP", city, p1, sold, archived, pending);

        JsonNode served = promoted(rentQuery());
        assertThat(listingIds(served.path("top"))).containsExactly(p1.id.toString());

        // The seller closes P1: it leaves serve with the index, not when the
        // placement is released (the placement list is even still cached here).
        p1.status = PropertyStatus.RENTED;
        p1.version++;
        publish(p1);
        await().atMost(Duration.ofSeconds(60))
                .untilAsserted(() -> assertThat(promoted(rentQuery()).path("top").size()).isZero());
    }

    // -- PL-2 / PL-3 (UAT-143) -----------------------------------------------------

    @Test
    void aPaidListingIsServedOnlyWhereItWouldBeFoundOrganically() {
        Home p1 = home();
        index(p1);
        place("SEARCH_TOP", city, p1);
        place("SEARCH_SIDEBAR", city, p1);
        // Even if monetization answered P1 for another city, matching would refuse it.
        place("SEARCH_TOP", "pune", p1);
        place("SEARCH_SIDEBAR", "pune", p1);

        // (a) rent, this city, 2 BHK, up to 45k: P1.
        JsonNode match = promoted(q -> rentQuery().accept(q.queryParam("bedrooms", 2).queryParam("maxPrice", 45000)));
        assertThat(listingIds(match.path("top"))).containsExactly(p1.id.toString());

        Map<String, Consumer<UriBuilder>> misses = new LinkedHashMap<>();
        misses.put("(b) buy", q -> q.queryParam("surfaces", "SEARCH_TOP,SEARCH_SIDEBAR")
                .queryParam("listingType", "SALE").queryParam("city", city));
        misses.put("(c) pune", q -> q.queryParam("surfaces", "SEARCH_TOP,SEARCH_SIDEBAR")
                .queryParam("listingType", "RENT").queryParam("city", "pune"));
        misses.put("(d) 3 BHK", q -> rentQuery().accept(q.queryParam("bedrooms", 3)));
        misses.put("(e) up to 30k", q -> rentQuery().accept(q.queryParam("maxPrice", 30000)));
        misses.put("(f) agents", q -> rentQuery().accept(q.queryParam("sellerType", "AGENT")));
        misses.put("(g) furnished", q -> rentQuery().accept(q.queryParam("furnishing", "FULLY_FURNISHED")));
        misses.put("(h) indiranagar", q -> rentQuery().accept(q.queryParam("localitySlugs", indiranagar)));
        misses.forEach((name, query) -> {
            JsonNode response = promoted(query);
            assertThat(response.path("top").size()).as("%s top", name).isZero();
            assertThat(response.path("sidebar").size()).as("%s sidebar", name).isZero();
        });
    }

    // -- PL-7 (UAT-144) --------------------------------------------------------------

    @Test
    void eligiblePlacementsRotateOnEveryResponse() {
        Home a = home();
        Home b = home();
        Home c = home();
        index(a, b, c);
        place("SEARCH_TOP", city, a, b, c);

        Set<List<String>> orders = new HashSet<>();
        Set<String> firsts = new HashSet<>();
        for (int i = 0; i < 20; i++) {
            List<String> order = listingIds(promoted(rentQuery()).path("top"));
            assertThat(order).containsExactlyInAnyOrder(a.id.toString(), b.id.toString(), c.id.toString());
            orders.add(order);
            firsts.add(order.get(0));
        }
        assertThat(orders).hasSizeGreaterThanOrEqualTo(2);
        assertThat(firsts).containsExactlyInAnyOrder(a.id.toString(), b.id.toString(), c.id.toString());
    }

    // -- PL-6 (UAT-147, UAT-155) ---------------------------------------------------

    @Test
    void localityTopFillsFirstAndNoListingIsShownTwice() {
        Home l1 = home();
        Home l2 = home();
        Home s1 = home();
        Home s2 = home();
        Home s3 = home();
        index(l1, l2, s1, s2, s3);
        place("LOCALITY_TOP", koramangala, l1, l2);
        place("SEARCH_TOP", city, s1, s2, s3);
        place("SEARCH_SIDEBAR", city, l1, l2, s1, s2, s3);

        Consumer<UriBuilder> koramangalaRent = q -> q
                .queryParam("surfaces", "LOCALITY_TOP,SEARCH_TOP,SEARCH_SIDEBAR")
                .queryParam("listingType", "RENT").queryParam("city", city)
                .queryParam("localitySlugs", koramangala);
        for (int i = 0; i < 10; i++) {
            JsonNode response = promoted(koramangalaRent);
            JsonNode top = response.path("top");
            assertThat(top.size()).isEqualTo(3);
            assertThat(listingIds(top)).doesNotHaveDuplicates().contains(l1.id.toString(), l2.id.toString());
            // LOCALITY_TOP first, positions and slots follow the order.
            assertThat(top.get(0).path("surface").asString()).isEqualTo("LOCALITY_TOP");
            assertThat(top.get(1).path("surface").asString()).isEqualTo("LOCALITY_TOP");
            assertThat(top.get(2).path("surface").asString()).isEqualTo("SEARCH_TOP");
            assertThat(top.get(2).path("position").asInt()).isEqualTo(3);
            assertThat(top.get(2).path("creativeSlot").asString()).isEqualTo("search_top_3");
            assertThat(top.get(0).path("creativeSlot").asString()).isEqualTo("locality_top_1");
            // The sidebar never repeats a top listing.
            assertThat(listingIds(response.path("sidebar"))).hasSize(1).doesNotContainAnyElementsOf(listingIds(top));
            assertThat(response.path("context").path("localitySlug").asString()).isEqualTo(koramangala);
        }

        // Two localities: no LOCALITY_TOP at all.
        JsonNode twoLocalities = promoted(q -> q.queryParam("surfaces", "LOCALITY_TOP,SEARCH_TOP")
                .queryParam("listingType", "RENT").queryParam("city", city)
                .queryParam("localitySlugs", koramangala, indiranagar));
        assertThat(twoLocalities.path("top").valueStream().map(i -> i.path("surface").asString()))
                .containsOnly("SEARCH_TOP");
        assertThat(twoLocalities.path("context").path("localitySlug").isNull()).isTrue();

        // The context echoes the canonical slug: a locality's URL slug is read
        // as the global one, and one the directory does not know is null (B2-W1-5).
        JsonNode byUrlSlug = promoted(q -> q.queryParam("surfaces", "LOCALITY_TOP").queryParam("city", city)
                .queryParam("localitySlugs", "koramangala"));
        assertThat(byUrlSlug.path("context").path("localitySlug").asString()).isEqualTo(koramangala);
        JsonNode unknown = promoted(q -> q.queryParam("surfaces", "LOCALITY_TOP").queryParam("city", city)
                .queryParam("localitySlugs", city + "-<script>"));
        assertThat(unknown.path("context").path("localitySlug").isNull()).isTrue();
        assertThat(unknown.path("top").size()).isZero();

        // A locality hub asks without a listing type: LOCALITY_TOP still serves.
        JsonNode hub = promoted(q -> q.queryParam("surfaces", "LOCALITY_TOP").queryParam("city", city)
                .queryParam("localitySlugs", koramangala));
        assertThat(listingIds(hub.path("top"))).containsExactlyInAnyOrder(l1.id.toString(), l2.id.toString());

        // SEARCH_TOP without a listing type is silently empty.
        JsonNode noType = promoted(q -> q.queryParam("surfaces", "SEARCH_TOP").queryParam("city", city));
        assertThat(noType.path("top").size()).isZero();
    }

    // -- SIMILAR_RAIL (F-06; UAT-159, UAT-161) ---------------------------------------

    @Test
    void theSimilarRailFollowsTheConquestRules() {
        UUID advertiserSeller = UUID.randomUUID();
        Home p1 = home(h -> h.owner = advertiserSeller);
        Home v1 = home(h -> h.price = 36_000);
        Home v2 = home(h -> h.price = 60_000);
        Home v3 = home(h -> h.bedrooms = 4);
        Home v4 = home(h -> h.listingType = ListingType.SALE);
        Home v5 = home(h -> {
            h.city = "Pune";
            h.locality = null;
        });
        Home v6 = home(h -> h.owner = advertiserSeller);
        Home office = home(h -> {
            h.propertyType = PropertyType.OFFICE;
            h.bedrooms = null;
        });
        Home optedOut = home(h -> h.conquestOptOut = true);
        index(p1, v1, v2, v3, v4, v5, v6, office, optedOut);
        place("SIMILAR_RAIL", city, p1);
        place("SIMILAR_RAIL", "pune", p1);

        JsonNode onV1 = rail(v1);
        assertThat(listingIds(onV1.path("rail"))).containsExactly(p1.id.toString());
        JsonNode item = onV1.path("rail").get(0);
        assertThat(item.path("creativeSlot").asString()).isEqualTo("similar_rail_1");
        assertThat(onV1.path("context").path("citySlug").asString()).isEqualTo(city);
        assertThat(onV1.path("context").path("listingType").asString()).isEqualTo("RENT");

        for (Home viewed : List.of(v2, v3, v4, v5, v6, office, optedOut)) {
            assertThat(rail(viewed).path("rail").size()).as("rail on %s", viewed.label).isZero();
        }
        // The advertiser is never sold its own listing's page either.
        assertThat(rail(p1).path("rail").size()).isZero();
        // Unknown listing: empty, not an error.
        ResponseEntity<JsonNode> unknown = get(q -> q.queryParam("surfaces", "SIMILAR_RAIL")
                .queryParam("forListing", UUID.randomUUID()));
        assertThat(unknown.getStatusCode().value()).isEqualTo(200);
        assertThat(unknown.getBody().path("rail").size()).isZero();
    }

    // -- PL-5 (UAT-146) --------------------------------------------------------------

    @Test
    void organicSearchIsTheSameWithAndWithoutLivePlacements() {
        Home a = home();
        Home b = home(h -> h.price = 30_000);
        index(a, b);

        String without = organic();
        place("SEARCH_TOP", city, b);
        place("SEARCH_SIDEBAR", city, a);
        assertThat(promoted(rentQuery()).path("top").size()).isEqualTo(1);
        String with = organic();
        assertThat(with).isEqualTo(without);
    }

    // -- tokens, headers, no contact data ---------------------------------------------

    @Test
    void cardsCarryAnAnonymousPromoTokenAndThePublicCacheHeaders() {
        Home p1 = home();
        index(p1);
        place("SEARCH_TOP", city, p1);

        ResponseEntity<JsonNode> response = get(rentQuery());
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL)).isEqualTo("public, max-age=60");
        assertThat(response.getHeaders().getFirst("X-Robots-Tag")).isEqualTo("noindex");

        JsonNode item = response.getBody().path("top").get(0);
        UUID placementId = UUID.fromString(item.path("placementId").asString());
        Map<String, Object> payload = signedTokens.verify(SignedTokens.PROMO, item.path("impressionToken").asString())
                .orElseThrow();
        assertThat(payload.keySet()).containsExactlyInAnyOrder("u", "p", "s", "l", "k", "n", "c", "iat", "exp");
        assertThat(payload).containsEntry("p", placementId.toString()).containsEntry("s", "SEARCH_TOP")
                .containsEntry("l", p1.id.toString()).containsEntry("k", city).containsEntry("n", 1)
                .containsEntry("c", "WEB");
        assertThat(((Number) payload.get("exp")).longValue() - ((Number) payload.get("iat")).longValue())
                .isEqualTo(Duration.ofHours(24).toSeconds());

        String body = response.getBody().toString();
        assertThat(body).doesNotContain(p1.owner.toString()).doesNotContain("ownerId").doesNotContain("phone")
                .doesNotContain("email");
        assertThat(item.path("listing").path("verified").asBoolean(true)).isFalse();

        // The same response for a signed-in caller: never personalised.
        JsonNode signedIn = http.get().uri(b -> {
            rentQuery().accept(b.path("/api/v1/search/promoted"));
            return b.build();
        }).header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.user(p1.owner,
                com.nivas.contracts.identity.Role.OWNER))).retrieve().body(JsonNode.class);
        assertThat(listingIds(signedIn.path("top"))).containsExactly(p1.id.toString());
    }

    // -- fail open ------------------------------------------------------------------

    @Test
    void aSlowMonetizationFailsOpenWithinTheBudget() {
        Home p1 = home();
        index(p1);
        place("SEARCH_TOP", city, p1);
        get(rentQuery()); // warm up the request path; fills the cache for this scope
        inventory.clear();

        monetizationDelayMillis.set(1_000);
        long started = System.nanoTime();
        ResponseEntity<JsonNode> response = get(rentQuery());
        long tookMillis = (System.nanoTime() - started) / 1_000_000;

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(tookMillis).isLessThan(400);
        assertThat(response.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL)).isEqualTo("public, max-age=10");
        assertThat(response.getBody().path("top").size()).isZero();
        assertThat(response.getBody().path("sidebar").size()).isZero();
        assertThat(response.getBody().path("rail").size()).isZero();
        assertThat(response.getBody().path("context").path("citySlug").asString()).isEqualTo(city);
    }

    // -- 400 invalid_parameter (§3.10) ---------------------------------------------------

    @Test
    void malformedRequestsAreInvalidParameters() {
        Map<String, Consumer<UriBuilder>> invalid = new LinkedHashMap<>();
        invalid.put("no surfaces", q -> q.queryParam("city", city));
        invalid.put("unknown surface", q -> q.queryParam("surfaces", "SEARCH_BOTTOM").queryParam("city", city));
        invalid.put("alert email", q -> q.queryParam("surfaces", "ALERT_EMAIL").queryParam("city", city));
        invalid.put("city home", q -> q.queryParam("surfaces", "CITY_HOME_HERO").queryParam("city", city));
        invalid.put("rail without listing", q -> q.queryParam("surfaces", "SIMILAR_RAIL"));
        invalid.put("rail mixed", q -> q.queryParam("surfaces", "SIMILAR_RAIL,SEARCH_TOP")
                .queryParam("forListing", UUID.randomUUID()).queryParam("city", city));
        invalid.put("listing without rail", q -> q.queryParam("surfaces", "SEARCH_TOP")
                .queryParam("forListing", UUID.randomUUID()).queryParam("city", city));
        invalid.put("bad listing id", q -> q.queryParam("surfaces", "SIMILAR_RAIL").queryParam("forListing", "x"));
        invalid.put("list without city", q -> q.queryParam("surfaces", "SEARCH_TOP").queryParam("listingType", "RENT"));
        invalid.put("min over max", q -> q.queryParam("surfaces", "SEARCH_TOP").queryParam("city", city)
                .queryParam("minPrice", 50000).queryParam("maxPrice", 1000));
        invalid.put("bad listing type", q -> q.queryParam("surfaces", "SEARCH_TOP").queryParam("city", city)
                .queryParam("listingType", "LEASE"));
        invalid.put("half a geo point", q -> q.queryParam("surfaces", "SEARCH_TOP").queryParam("city", city)
                .queryParam("lat", 12.9));
        invalid.forEach((name, query) -> {
            ResponseEntity<JsonNode> response = get(query);
            assertThat(response.getStatusCode().value()).as(name).isEqualTo(400);
            assertThat(response.getBody().path("code").asString()).as(name).isEqualTo("invalid_parameter");
        });
    }

    // -- home pages (UAT-049, UAT-055 unchanged; items gain promotion) ------------------

    @Test
    void cityHomePromotedItemsCarryAPromotionBlock() {
        Home featured = home();
        Home organic = home();
        index(featured, organic);
        registerCity(city, "Promoville");
        UUID placementId = UUID.randomUUID();
        when(placements.live(anyString(), any())).thenAnswer(call -> {
            String surface = call.getArgument(0);
            if (PlacementClient.CITY_HOME_FEATURED.equals(surface) && city.equals(call.getArgument(1))) {
                return new LivePlacements(surface, city, List.of(featured.id),
                        List.of(new LivePlacement(placementId, featured.id, 0, LocalDate.now().plusDays(10))), false);
            }
            return new LivePlacements(surface, call.getArgument(1), List.of(), false);
        });

        JsonNode page = http.get().uri("/api/v1/home/{city}", city).retrieve().body(JsonNode.class);
        JsonNode section = page.path("sections").valueStream()
                .filter(s -> "featured".equals(s.path("id").asString())).findFirst().orElseThrow();
        assertThat(section.path("kind").asString()).isEqualTo("PROMOTED");
        JsonNode promotion = section.path("listings").get(0).path("promotion");
        assertThat(promotion.path("surface").asString()).isEqualTo("CITY_HOME_FEATURED");
        assertThat(promotion.path("position").asInt()).isEqualTo(1);
        assertThat(promotion.path("creativeSlot").asString()).isEqualTo("city_home_featured_1");
        assertThat(promotion.path("placementId").asString()).isEqualTo(placementId.toString());
        Map<String, Object> payload = signedTokens.verify(SignedTokens.PROMO,
                promotion.path("impressionToken").asString()).orElseThrow();
        assertThat(payload).containsEntry("s", "CITY_HOME_FEATURED").containsEntry("k", city)
                .containsEntry("l", featured.id.toString()).containsEntry("c", "WEB");

        // Organic sections carry no promotion block.
        page.path("sections").valueStream().filter(s -> "ORGANIC".equals(s.path("kind").asString()))
                .flatMap(s -> s.path("listings").valueStream())
                .forEach(l -> assertThat(l.has("promotion")).isFalse());
    }

    /**
     * W3-QA1-BE2-3: a promoted card's token is signed per build, yet the ETag stays strong. The same page is served
     * again, byte for byte, while its content holds, and answers 304; a new placement is new content.
     */
    @Test
    void cityHomeWithPromotedItemsKeepsAStrongEtag() throws InterruptedException {
        Home featured = home();
        Home organic = home();
        index(featured, organic);
        registerCity(city, "Etagville");
        List<UUID> placementIds = new java.util.concurrent.CopyOnWriteArrayList<>(List.of(UUID.randomUUID()));
        when(placements.live(anyString(), any())).thenAnswer(call -> {
            String surface = call.getArgument(0);
            if (PlacementClient.CITY_HOME_FEATURED.equals(surface) && city.equals(call.getArgument(1))) {
                return new LivePlacements(surface, city, List.of(featured.id), List.of(new LivePlacement(
                        placementIds.get(placementIds.size() - 1), featured.id, 0, LocalDate.now().plusDays(10))),
                        false);
            }
            return new LivePlacements(surface, call.getArgument(1), List.of(), false);
        });

        ResponseEntity<String> first = http.get().uri("/api/v1/home/{city}", city).retrieve().toEntity(String.class);
        assertThat(first.getStatusCode().value()).as(first.getBody()).isEqualTo(200);
        assertThat(first.getBody()).contains("impressionToken");
        String etag = first.getHeaders().getETag();
        assertThat(etag).startsWith("\"").doesNotStartWith("W/");
        assertThat(first.getHeaders().getLastModified()).isPositive();

        // Past the next second, a fresh build would sign a different token.
        Thread.sleep(1_100);
        ResponseEntity<String> again = http.get().uri("/api/v1/home/{city}", city).retrieve().toEntity(String.class);
        assertThat(again.getBody()).isEqualTo(first.getBody());
        assertThat(again.getHeaders().getETag()).isEqualTo(etag);
        assertThat(again.getHeaders().getLastModified()).isEqualTo(first.getHeaders().getLastModified());

        ResponseEntity<String> notModified = http.get().uri("/api/v1/home/{city}", city)
                .header(HttpHeaders.IF_NONE_MATCH, etag).retrieve().toEntity(String.class);
        assertThat(notModified.getStatusCode().value()).isEqualTo(304);
        assertThat(notModified.getBody()).isNull();

        placementIds.add(UUID.randomUUID());
        ResponseEntity<String> changed = http.get().uri("/api/v1/home/{city}", city)
                .header(HttpHeaders.IF_NONE_MATCH, etag).retrieve().toEntity(String.class);
        assertThat(changed.getStatusCode().value()).isEqualTo(200);
        assertThat(changed.getHeaders().getETag()).isNotEqualTo(etag);
        assertThat(changed.getBody()).contains(placementIds.get(1).toString());
    }

    // -- POST /internal/search/promoted (F-07) -------------------------------------------

    @Test
    void theAlertSponsorMatchesTheSavedSearchAndNeverTheRecipientsOwnListing() {
        Home sponsor = home();
        Home other = home(h -> h.bedrooms = 3);
        index(sponsor, other);
        place("ALERT_EMAIL", "", sponsor, other);

        Map<String, Object> criteria = Map.of("city", city, "listingType", "RENT", "bedrooms", 2);
        JsonNode alert = internal(criteria, List.of(), null);
        assertThat(alert.path("alert").size()).isEqualTo(1);
        JsonNode item = alert.path("alert").get(0);
        assertThat(item.path("listing").path("id").asString()).isEqualTo(sponsor.id.toString());
        assertThat(item.path("creativeSlot").asString()).isEqualTo("alert_email_1");
        assertThat(item.path("position").asInt()).isEqualTo(1);
        for (String key : List.of("emailToken", "inAppToken")) {
            Map<String, Object> payload = signedTokens.verify(SignedTokens.PROMO, item.path(key).asString())
                    .orElseThrow();
            assertThat(payload).containsEntry("s", "ALERT_EMAIL").containsEntry("k", "")
                    .containsEntry("l", sponsor.id.toString());
            assertThat(((Number) payload.get("exp")).longValue() - ((Number) payload.get("iat")).longValue())
                    .as(key).isEqualTo(Duration.ofDays(30).toSeconds());
        }

        assertThat(internal(criteria, List.of(sponsor.id), null).path("alert").size()).isZero();
        assertThat(internal(criteria, List.of(), sponsor.owner).path("alert").size()).isZero();

        // Service token only.
        ResponseEntity<JsonNode> anonymous = http.post().uri("/internal/search/promoted")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("surfaces", List.of("ALERT_EMAIL"), "criteria", criteria))
                .retrieve().toEntity(JsonNode.class);
        assertThat(anonymous.getStatusCode().value()).isIn(401, 403);
    }

    // -- helpers ---------------------------------------------------------------------------

    /** A listing under test; defaults are a 2 BHK owner rental at 40k in Koramangala. */
    final class Home {
        UUID id = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        long version = 1;
        String label = "home";
        PropertyStatus status = PropertyStatus.ACTIVE;
        ListingType listingType = ListingType.RENT;
        PropertyType propertyType = PropertyType.APARTMENT;
        Short bedrooms = 2;
        long price = 40_000;
        SellerType sellerType = SellerType.OWNER;
        Furnishing furnishing = Furnishing.SEMI_FURNISHED;
        String city = PromotedServeIT.this.city;
        String locality = koramangala;
        boolean conquestOptOut;

        ListingSnapshot snapshot() {
            Instant now = Instant.now();
            String citySlug = com.nivas.common.Slugs.slugify(city);
            String urlSlug = locality == null ? null : locality.substring(citySlug.length() + 1);
            return new ListingSnapshot(id, version, owner, status, "A home in " + city, "Quiet and bright.",
                    listingType, propertyType, PossessionStatus.READY_TO_MOVE, null, null, furnishing, List.of(),
                    bedrooms == null ? null : (short) bedrooms, (short) 2, (short) 1, (short) 3, (short) 10,
                    (short) 5, 900, 1100, BigDecimal.valueOf(price), null, BigDecimal.ZERO, null, null, false,
                    locality == null ? null : UUID.nameUUIDFromBytes(locality.getBytes()), locality,
                    locality == null ? null : "Koramangala", city, "Karnataka", "560034", null, 12.93, 77.62,
                    null, false, 0L, 3, "https://img.example/1.jpg", 70, null,
                    status == PropertyStatus.ACTIVE ? now : null, now.plus(Duration.ofDays(60)), now, now,
                    "k7m2" + id.toString().substring(0, 4), null, citySlug, urlSlug, sellerType, null, null,
                    conquestOptOut);
        }
    }

    private Home home() {
        return new Home();
    }

    private Home home(Consumer<Home> change) {
        Home home = new Home();
        change.accept(home);
        return home;
    }

    private void publish(Home home) {
        ListingSnapshot snapshot = home.snapshot();
        kafka.send(Topics.LISTING, snapshot.id().toString(), codec.write(codec.envelope(EventTypes.LISTING_CHANGED,
                snapshot.id().toString(), snapshot.version(), snapshot))).join();
    }

    /** Publishes every home and waits until each is indexed (searchable when ACTIVE). */
    private void index(Home... homes) {
        for (Home home : homes) {
            publish(home);
        }
        Set<String> cities = new HashSet<>();
        for (Home home : homes) {
            cities.add(home.city);
        }
        for (String c : cities) {
            long active = java.util.Arrays.stream(homes)
                    .filter(h -> h.city.equals(c) && h.status == PropertyStatus.ACTIVE).count();
            await().atMost(TIMEOUT).untilAsserted(() -> assertThat(http.get()
                    .uri(b -> b.path("/api/v1/search").queryParam("city", c).queryParam("size", 50).build())
                    .retrieve().body(JsonNode.class).path("results").path("totalElements").asLong())
                    .isGreaterThanOrEqualTo(active));
        }
    }

    private void place(String surface, String scope, Home... homes) {
        List<LivePlacement> slots = new ArrayList<>(live.getOrDefault(surface + "|" + scope, List.of()));
        for (Home home : homes) {
            slots.add(new LivePlacement(UUID.randomUUID(), home.id, slots.size(), LocalDate.now().plusDays(20)));
        }
        live.put(surface + "|" + scope, List.copyOf(slots));
        inventory.clear();
    }

    private Consumer<UriBuilder> rentQuery() {
        return q -> q.queryParam("surfaces", "SEARCH_TOP,SEARCH_SIDEBAR").queryParam("listingType", "RENT")
                .queryParam("city", city);
    }

    private ResponseEntity<JsonNode> get(Consumer<UriBuilder> query) {
        return http.get().uri(b -> {
            query.accept(b.path("/api/v1/search/promoted"));
            return b.build();
        }).retrieve().toEntity(JsonNode.class);
    }

    private JsonNode promoted(Consumer<UriBuilder> query) {
        ResponseEntity<JsonNode> response = get(query);
        assertThat(response.getStatusCode().value()).as("%s", response.getBody()).isEqualTo(200);
        return response.getBody();
    }

    private JsonNode rail(Home viewed) {
        return promoted(q -> q.queryParam("surfaces", "SIMILAR_RAIL").queryParam("forListing", viewed.id));
    }

    /** The organic response with its timing field zeroed: everything a page renders from. */
    private String organic() {
        String body = http.get().uri(b -> b.path("/api/v1/search").queryParam("city", city)
                .queryParam("listingType", "RENT").build()).retrieve().body(String.class);
        return body.replaceAll("\"tookMillis\":\\d+", "\"tookMillis\":0");
    }

    private JsonNode internal(Map<String, Object> criteria, List<UUID> excludeListingIds, UUID excludeOwnerId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("surfaces", List.of("ALERT_EMAIL"));
        body.put("criteria", criteria);
        body.put("excludeListingIds", excludeListingIds);
        body.put("excludeOwnerId", excludeOwnerId);
        ResponseEntity<JsonNode> response = http.post().uri("/internal/search/promoted")
                .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.service("engagement-service")))
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve().toEntity(JsonNode.class);
        assertThat(response.getStatusCode().value()).as("%s", response.getBody()).isEqualTo(200);
        return response.getBody();
    }

    private void registerCity(String slug, String name) {
        PlacesClient.Directory current = places.cached().orElse(null);
        List<PlacesClient.City> cities = new ArrayList<>(current == null ? List.of() : current.cities());
        cities.add(new PlacesClient.City(slug, name, "Karnataka", true));
        places.replace(new PlacesClient.Directory(current == null ? 1 : current.version() + 1, cities,
                current == null ? List.of() : current.localities(),
                current == null ? List.of() : current.aliases()));
    }

    /** Adds the test city's localities to the places directory, keeping what is there. */
    private void registerLocalities(String citySlug, String... slugs) {
        PlacesClient.Directory current = places.cached().orElse(null);
        List<PlacesClient.Locality> localities = new ArrayList<>(current == null ? List.of() : current.localities());
        for (String slug : slugs) {
            String urlSlug = slug.substring(citySlug.length() + 1);
            localities.add(new PlacesClient.Locality(slug, urlSlug, urlSlug, citySlug, null, null));
        }
        places.replace(new PlacesClient.Directory(current == null ? 1 : current.version() + 1,
                current == null ? List.of() : current.cities(), localities,
                current == null ? List.of() : current.aliases()));
    }

    private static List<String> listingIds(JsonNode items) {
        return StreamSupport.stream(items.spliterator(), false)
                .map(i -> i.path("listing").path("id").asString())
                .toList();
    }
}
