package com.nivas.relax;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.stream.StreamSupport;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.client.RestClient;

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
import com.nivas.placement.PlacementClient.LivePlacements;
import com.nivas.places.PlacesClient;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;

import tools.jackson.databind.JsonNode;

/**
 * Few-or-no-results help, BE2-24 (§3.12; F-18, F-19; UAT-200 API, UAT-202 API).
 *
 * <p>Every count is checked against what {@code /search} returns for the request
 * the chip would lead to. Same application context as {@code PromotedServeIT}
 * and {@code StatsIT}; each test has its own made-up city.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = { "nivas.rate-limit.search.permits=100000",
                "nivas.search.sitemap-bucket-page-size=2" })
@Import({ Containers.Elasticsearch.class, Containers.Kafka.class, Containers.Redis.class })
@ActiveProfiles("test")
@RequiresDocker
class RelaxationsIT {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    @MockitoBean
    PlacementClient placements;

    @Autowired
    KafkaTemplate<String, String> kafka;

    @Autowired
    EventCodec codec;

    @Autowired
    PlacesClient places;

    @LocalServerPort
    int port;

    RestClient http;

    String city;
    String koramangala;
    String hsr;
    String indiranagar;
    String whitefield;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> {
                })
                .build();
        when(placements.liveWithin(anyString(), any())).thenAnswer(call -> new LivePlacements(call.getArgument(0),
                call.getArgument(1), List.of(), List.of(), false));
        when(placements.live(anyString(), any())).thenAnswer(call -> new LivePlacements(call.getArgument(0),
                call.getArgument(1), List.of(), false));

        int n = ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999);
        city = "relaxville" + n;
        koramangala = city + "-koramangala";
        hsr = city + "-hsr-layout";
        indiranagar = city + "-indiranagar";
        whitefield = city + "-whitefield";
        PlacesClient.Directory current = places.cached().orElse(null);
        List<PlacesClient.City> cities = new ArrayList<>(current == null ? List.of() : current.cities());
        cities.add(new PlacesClient.City(city, "Relaxville " + n, "Karnataka", true));
        List<PlacesClient.Locality> localities = new ArrayList<>(current == null ? List.of() : current.localities());
        localities.add(locality(koramangala, "Koramangala", 12.9352, 77.6245));
        localities.add(locality(hsr, "HSR Layout", 12.9116, 77.6474));
        localities.add(locality(indiranagar, "Indiranagar", 12.9784, 77.6408));
        localities.add(locality(whitefield, "Whitefield", 12.9698, 77.7500));
        places.replace(new PlacesClient.Directory(current == null ? 1 : current.version() + 1, cities, localities,
                current == null ? List.of() : current.aliases()));
    }

    @Test
    void aZeroResultSearchOffersEachPresentFilterWithTheCountSearchWouldShow() {
        List<Home> fixture = new ArrayList<>();
        // Koramangala: no owner 3 BHK at or under 20k.
        fixture.add(home(3, 25_000, koramangala));
        fixture.add(home(3, 30_000, koramangala));
        fixture.add(home(3, 23_000, koramangala));
        fixture.add(home(2, 18_000, koramangala));
        fixture.add(home(2, 19_000, koramangala));
        fixture.add(home(1, 15_000, koramangala));
        Home agent = home(3, 17_000, koramangala);
        agent.sellerType = SellerType.AGENT;
        fixture.add(agent);
        // The same search finds homes next door.
        fixture.add(home(3, 19_000, hsr));
        fixture.add(home(3, 20_000, hsr));
        fixture.add(home(3, 15_000, indiranagar));
        index(fixture);

        Map<String, String> params = new LinkedHashMap<>();
        params.put("city", city);
        params.put("listingType", "RENT");
        params.put("localitySlugs", koramangala);
        params.put("bedrooms", "3");
        params.put("maxPrice", "20000");
        params.put("sellerType", "OWNER");

        ResponseEntity<JsonNode> response = relaxations(params);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("public, max-age=60");
        JsonNode body = response.getBody();
        assertThat(body.path("total").asLong()).isZero().isEqualTo(searchTotal(params));

        // Remove one filter: the chip's count is /search's total without it.
        Map<String, Long> chips = new LinkedHashMap<>();
        Map<String, String> labels = new LinkedHashMap<>();
        body.path("removeFilters").forEach(chip -> {
            chips.put(chip.path("param").asString(), chip.path("count").asLong());
            labels.put(chip.path("param").asString(), chip.path("label").asString());
        });
        assertThat(chips).containsOnlyKeys("bedrooms", "maxPrice", "sellerType");
        assertThat(chips.get("bedrooms")).isEqualTo(3).isEqualTo(searchTotal(without(params, "bedrooms")));
        assertThat(chips.get("maxPrice")).isEqualTo(3).isEqualTo(searchTotal(without(params, "maxPrice")));
        assertThat(chips.get("sellerType")).isEqualTo(1).isEqualTo(searchTotal(without(params, "sellerType")));
        assertThat(labels).containsEntry("bedrooms", "3 BHK").containsEntry("maxPrice", "Under ₹20,000")
                .containsEntry("sellerType", "Owner only");

        // Widen budget: +20 %, and the count is /search's at that budget.
        assertThat(body.path("widenBudget").path("maxPrice").decimalValue()).isEqualByComparingTo("24000");
        Map<String, String> widened = new LinkedHashMap<>(params);
        widened.put("maxPrice", "24000");
        assertThat(body.path("widenBudget").path("count").asLong()).isEqualTo(1).isEqualTo(searchTotal(widened));

        // Nearby localities, nearest first, only those with matches.
        JsonNode nearby = body.path("nearbyLocalities");
        assertThat(StreamSupport.stream(nearby.spliterator(), false).map(r -> r.path("slug").asString()).toList())
                .containsExactly(hsr, indiranagar);
        assertThat(nearby.get(0).path("urlSlug").asString()).isEqualTo("hsr-layout");
        assertThat(nearby.get(0).path("name").asString()).isEqualTo("HSR Layout");
        for (JsonNode row : nearby) {
            Map<String, String> there = new LinkedHashMap<>(params);
            there.put("localitySlugs", row.path("slug").asString());
            assertThat(row.path("count").asLong()).isEqualTo(searchTotal(there));
        }
        assertThat(nearby.get(0).path("count").asLong()).isEqualTo(2);
    }

    @Test
    void onlyFiltersInTheRequestAreOfferedAndAtMostSixCountsAreRun() {
        List<Home> fixture = new ArrayList<>();
        fixture.add(home(2, 30_000, koramangala));
        Home furnished = home(3, 90_000, hsr);
        furnished.furnishing = Furnishing.FULLY_FURNISHED;
        fixture.add(furnished);
        index(fixture);

        // Seven filters that can be dropped and a budget: the count for the
        // search itself and the wider budget leave room for four removals,
        // taken in the documented order.
        Map<String, String> params = new LinkedHashMap<>();
        params.put("city", city);
        params.put("bedrooms", "3");
        params.put("maxPrice", "50000");
        params.put("propertyTypes", "VILLA");
        params.put("furnishing", "FULLY_FURNISHED");
        params.put("sellerType", "OWNER");
        params.put("minPrice", "10000");
        params.put("amenities", "GYM");
        JsonNode body = relaxations(params).getBody();
        List<String> offered = StreamSupport.stream(body.path("removeFilters").spliterator(), false)
                .map(r -> r.path("param").asString()).toList();
        assertThat(offered).isSubsetOf("bedrooms", "maxPrice", "propertyTypes", "furnishing");
        assertThat(body.path("nearbyLocalities").size()).as("no locality in the request").isZero();

        // A search with nothing to drop offers nothing.
        JsonNode bare = relaxations(Map.of("city", city)).getBody();
        assertThat(bare.path("total").asLong()).isEqualTo(2);
        assertThat(bare.path("removeFilters").size()).isZero();
        assertThat(bare.path("widenBudget").isNull()).isTrue();
        assertThat(bare.path("nearbyLocalities").size()).isZero();

        // Only bedrooms present: only bedrooms offered.
        JsonNode one = relaxations(Map.of("city", city, "bedrooms", "4")).getBody();
        assertThat(StreamSupport.stream(one.path("removeFilters").spliterator(), false)
                .map(r -> r.path("param").asString() + ":" + r.path("label").asString() + ":" + r.path("count").asLong())
                .toList()).containsExactly("bedrooms:4+ BHK:2");
    }

    @Test
    void sellerTypeIsHonouredOnRelaxations() {
        List<Home> fixture = new ArrayList<>();
        fixture.add(home(2, 30_000, koramangala));
        Home agent = home(2, 31_000, koramangala);
        agent.sellerType = SellerType.AGENT;
        fixture.add(agent);
        index(fixture);

        for (String type : List.of("OWNER", "AGENT")) {
            Map<String, String> params = Map.of("city", city, "sellerType", type, "maxPrice", "29000");
            JsonNode body = relaxations(params).getBody();
            assertThat(body.path("total").asLong()).isZero();
            assertThat(body.path("widenBudget").path("count").asLong()).as(type).isEqualTo(1)
                    .isEqualTo(searchTotal(Map.of("city", city, "sellerType", type, "maxPrice", "34800")));
        }
        assertThat(relaxations(Map.of("city", city, "sellerType", "BROKER")).getBody().path("code").asString())
                .isEqualTo("invalid_parameter");
    }

    // -- fixture -----------------------------------------------------------------------

    final class Home {
        UUID id = UUID.randomUUID();
        int bedrooms;
        long price;
        String locality;
        SellerType sellerType = SellerType.OWNER;
        Furnishing furnishing = Furnishing.SEMI_FURNISHED;

        ListingSnapshot snapshot() {
            Instant now = Instant.now();
            String urlSlug = locality.substring(city.length() + 1);
            return new ListingSnapshot(id, 1L, UUID.randomUUID(), PropertyStatus.ACTIVE, "A home in " + city,
                    "Quiet and bright.", ListingType.RENT, PropertyType.APARTMENT, PossessionStatus.READY_TO_MOVE,
                    null, null, furnishing, List.of(), (short) bedrooms, (short) 2, (short) 1, (short) 3,
                    (short) 10, (short) 5, 900, 1100, BigDecimal.valueOf(price), null, BigDecimal.ZERO, null, null,
                    false, UUID.nameUUIDFromBytes(locality.getBytes()), locality, urlSlug, city, "Karnataka",
                    "560034", null, 12.93, 77.62, null, false, 0L, 3, "https://img.example/1.jpg", 70, null, now,
                    now.plus(Duration.ofDays(60)), now, now, "r7x7" + id.toString().substring(0, 4), null, city,
                    urlSlug, sellerType, null, null, false);
        }
    }

    private Home home(int bedrooms, long price, String locality) {
        Home home = new Home();
        home.bedrooms = bedrooms;
        home.price = price;
        home.locality = locality;
        return home;
    }

    private void index(List<Home> homes) {
        for (Home home : homes) {
            ListingSnapshot snapshot = home.snapshot();
            kafka.send(Topics.LISTING, snapshot.id().toString(), codec.write(codec.envelope(
                    EventTypes.LISTING_CHANGED, snapshot.id().toString(), snapshot.version(), snapshot))).join();
        }
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(searchTotal(Map.of("city", city)))
                .isEqualTo(homes.size()));
    }

    private PlacesClient.Locality locality(String slug, String name, double lat, double lon) {
        return new PlacesClient.Locality(slug, slug.substring(city.length() + 1), name, city, lat, lon);
    }

    private static Map<String, String> without(Map<String, String> params, String name) {
        Map<String, String> copy = new LinkedHashMap<>(params);
        copy.remove(name);
        return copy;
    }

    private long searchTotal(Map<String, String> params) {
        return get("/api/v1/search", params).getBody().path("results").path("totalElements").asLong();
    }

    private ResponseEntity<JsonNode> relaxations(Map<String, String> params) {
        return get("/api/v1/search/relaxations", params);
    }

    private ResponseEntity<JsonNode> get(String path, Map<String, String> params) {
        Consumer<org.springframework.web.util.UriBuilder> query = b -> params.forEach(b::queryParam);
        return http.get().uri(b -> {
            query.accept(b.path(path));
            return b.build();
        }).retrieve().toEntity(JsonNode.class);
    }
}
