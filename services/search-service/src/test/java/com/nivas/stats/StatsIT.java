package com.nivas.stats;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.StreamSupport;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriBuilder;

import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.identity.Role;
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
import com.nivas.testsupport.TestTokens;

import tools.jackson.databind.JsonNode;

/**
 * Place statistics, nearby localities and the internal price reference, BE2-23
 * (§3.12; F-20, F-26; UAT-204 API, UAT-205 data).
 *
 * <p>Listings go through the real pipeline (Kafka → Elasticsearch); the places
 * directory is installed per test. Every test uses its own made-up city, and
 * the application context is the one {@code PromotedServeIT} uses (same
 * properties, imports and mock), so the containers start once.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = { "nivas.rate-limit.search.permits=100000",
                "nivas.search.sitemap-bucket-page-size=2" })
@Import({ Containers.Elasticsearch.class, Containers.Kafka.class, Containers.Redis.class })
@ActiveProfiles("test")
@RequiresDocker
class StatsIT {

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

    int n;
    String city;
    String otherCity;
    String koramangala;
    String indiranagar;
    String hsr;
    String whitefield;
    String far;
    String otherCityNeighbour;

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

        n = ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999);
        city = "statsville" + n;
        otherCity = "otherville" + n;
        koramangala = city + "-koramangala";
        indiranagar = city + "-indiranagar";
        hsr = city + "-hsr-layout";
        whitefield = city + "-whitefield";
        far = city + "-no-centroid";
        otherCityNeighbour = otherCity + "-next-door";

        PlacesClient.Directory current = places.cached().orElse(null);
        List<PlacesClient.City> cities = new ArrayList<>(current == null ? List.of() : current.cities());
        cities.add(new PlacesClient.City(city, "Statsville " + n, "Karnataka", true));
        cities.add(new PlacesClient.City(otherCity, "Otherville " + n, "Karnataka", true));
        List<PlacesClient.Locality> localities = new ArrayList<>(current == null ? List.of() : current.localities());
        // Real Bengaluru centroids, so the order by distance is the one a resident expects.
        localities.add(locality(koramangala, "Koramangala", city, 12.9352, 77.6245));
        localities.add(locality(hsr, "HSR Layout", city, 12.9116, 77.6474));
        localities.add(locality(indiranagar, "Indiranagar", city, 12.9784, 77.6408));
        localities.add(locality(whitefield, "Whitefield", city, 12.9698, 77.7500));
        localities.add(locality(far, "No Centroid", city, null, null));
        // Closer to Koramangala than anything, but in another city.
        localities.add(locality(otherCityNeighbour, "Next Door", otherCity, 12.9360, 77.6250));
        places.replace(new PlacesClient.Directory(current == null ? 1 : current.version() + 1, cities, localities,
                current == null ? List.of() : current.aliases()));
    }

    // -- GET /api/v1/search/stats ------------------------------------------------------

    @Test
    void statsEqualAHandCountOverTheFixture() {
        List<Home> fixture = new ArrayList<>();
        // Koramangala rent: 2 BHK ×3 (median 50k), 3 BHK ×2 (too few), 5 BHK ×3 (the "4+" row).
        fixture.add(home(h -> h.rent(2, 40_000)));
        fixture.add(home(h -> h.rent(2, 70_000).seller(SellerType.AGENT)));
        fixture.add(home(h -> h.rent(2, 50_000)));
        fixture.add(home(h -> h.rent(3, 60_000)));
        fixture.add(home(h -> h.rent(3, 80_000).seller(SellerType.AGENT)));
        fixture.add(home(h -> h.rent(5, 100_000)));
        fixture.add(home(h -> h.rent(4, 140_000)));
        fixture.add(home(h -> h.rent(6, 120_000)));
        // Koramangala sale: two homes, too few for a range there.
        fixture.add(home(h -> h.sale(3, 9_500_000)));
        fixture.add(home(h -> h.sale(4, 31_000_000).seller(SellerType.AGENT)));
        // Elsewhere in the city: three 1 BHK rents, a third sale, an office.
        fixture.add(home(h -> h.rent(1, 20_000).in(indiranagar)));
        fixture.add(home(h -> h.rent(1, 22_000).in(indiranagar)));
        fixture.add(home(h -> h.rent(1, 24_000).in(hsr).seller(SellerType.AGENT)));
        fixture.add(home(h -> h.sale(2, 12_000_000).in(hsr)));
        fixture.add(home(h -> {
            h.rent(0, 90_000);
            h.bedrooms = null;
            h.propertyType = PropertyType.OFFICE;
            h.locality = whitefield;
        }));
        // Not live: counted nowhere.
        fixture.add(home(h -> {
            h.rent(2, 10_000);
            h.status = PropertyStatus.RENTED;
        }));
        fixture.add(home(h -> {
            h.sale(2, 1_000_000);
            h.status = PropertyStatus.PENDING_REVIEW;
        }));
        index(fixture);

        // The locality.
        ResponseEntity<JsonNode> response = stats(q -> q.queryParam("citySlug", city)
                .queryParam("localitySlug", koramangala));
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("public, max-age=600");
        JsonNode body = response.getBody();
        List<Home> live = fixture.stream().filter(h -> h.status == PropertyStatus.ACTIVE).toList();
        Predicate<Home> inKoramangala = h -> koramangala.equals(h.locality);

        assertThat(body.path("asOf").asString()).isEqualTo(LocalDate.now(ZoneId.of("Asia/Kolkata")).toString());
        assertThat(body.path("live").path("rent").asLong()).isEqualTo(count(live, inKoramangala, ListingType.RENT))
                .isEqualTo(8);
        assertThat(body.path("live").path("sale").asLong()).isEqualTo(count(live, inKoramangala, ListingType.SALE))
                .isEqualTo(2);
        assertThat(rows(body.path("medianRentByBhk"))).containsExactly("2:50000:3", "4:120000:3");
        assertThat(body.path("salePrice").isNull()).as("two sales are too few for a range").isTrue();
        assertThat(rows(body.path("typeMix"), "propertyType")).containsExactly("APARTMENT:10");
        assertThat(body.path("ownerListings").path("rent").asLong())
                .isEqualTo(count(live, inKoramangala.and(h -> h.sellerType == SellerType.OWNER), ListingType.RENT))
                .isEqualTo(6);
        assertThat(body.path("ownerListings").path("sale").asLong()).isEqualTo(1);

        // The whole city, by its slug, its name in any case: the same numbers.
        for (String spelling : List.of(city, "STATSVILLE " + city.substring("statsville".length()))) {
            JsonNode whole = stats(q -> q.queryParam("citySlug", spelling)).getBody();
            assertThat(whole.path("live").path("rent").asLong())
                    .isEqualTo(count(live, h -> true, ListingType.RENT)).isEqualTo(12);
            assertThat(whole.path("live").path("sale").asLong()).isEqualTo(3);
            assertThat(rows(whole.path("medianRentByBhk"))).containsExactly("1:22000:3", "2:50000:3",
                    "4:120000:3");
            assertThat(whole.path("salePrice").path("min").decimalValue()).isEqualByComparingTo("9500000");
            assertThat(whole.path("salePrice").path("max").decimalValue()).isEqualByComparingTo("31000000");
            assertThat(whole.path("salePrice").path("count").asLong()).isEqualTo(3);
            assertThat(rows(whole.path("typeMix"), "propertyType")).containsExactly("APARTMENT:14", "OFFICE:1");
            // Six in Koramangala, two in Indiranagar and the office.
            assertThat(whole.path("ownerListings").path("rent").asLong()).isEqualTo(9);
            assertThat(whole.path("ownerListings").path("sale").asLong()).isEqualTo(2);
        }

        // The locality by its URL slug within the city.
        JsonNode byUrlSlug = stats(q -> q.queryParam("citySlug", city).queryParam("localitySlug", "koramangala"))
                .getBody();
        assertThat(byUrlSlug.path("live").path("rent").asLong()).isEqualTo(8);

        assertNoReviewData(body);
    }

    @Test
    void aPlaceWithNoListingsHasZerosAndNoRows() {
        JsonNode body = stats(q -> q.queryParam("citySlug", city).queryParam("localitySlug", whitefield)).getBody();
        assertThat(body.path("live").path("rent").asLong()).isZero();
        assertThat(body.path("live").path("sale").asLong()).isZero();
        assertThat(body.path("medianRentByBhk").size()).isZero();
        assertThat(body.path("salePrice").isNull()).isTrue();
        assertThat(body.path("typeMix").size()).isZero();
    }

    @Test
    void anUnknownPlaceIsPlaceNotFound() {
        List<Consumer<UriBuilder>> unknown = List.of(
                q -> q.queryParam("citySlug", "atlantis"),
                q -> q.queryParam("citySlug", city).queryParam("localitySlug", city + "-atlantis"),
                // A real locality, but of another city.
                q -> q.queryParam("citySlug", city).queryParam("localitySlug", otherCityNeighbour));
        for (Consumer<UriBuilder> query : unknown) {
            ResponseEntity<JsonNode> response = stats(query);
            assertThat(response.getStatusCode().value()).isEqualTo(404);
            assertThat(response.getBody().path("code").asString()).isEqualTo("place_not_found");
        }
        ResponseEntity<JsonNode> missing = stats(q -> q.queryParam("localitySlug", koramangala));
        assertThat(missing.getStatusCode().value()).isEqualTo(400);
        assertThat(missing.getBody().path("code").asString()).isEqualTo("invalid_parameter");

        ResponseEntity<JsonNode> nearby = nearby(q -> q.queryParam("localitySlug", city + "-atlantis"));
        assertThat(nearby.getStatusCode().value()).isEqualTo(404);
        assertThat(nearby.getBody().path("code").asString()).isEqualTo("place_not_found");
    }

    // -- GET /api/v1/search/nearby-localities ----------------------------------------

    @Test
    void nearbyLocalitiesAreTheSameCitySortedByDistanceWithLiveCounts() {
        List<Home> fixture = new ArrayList<>();
        // HSR Layout: three live 2 BHK rents (median 48k) and a sale.
        fixture.add(home(h -> h.rent(2, 45_000).in(hsr)));
        fixture.add(home(h -> h.rent(2, 48_000).in(hsr)));
        fixture.add(home(h -> h.rent(2, 52_000).in(hsr)));
        fixture.add(home(h -> h.sale(3, 15_000_000).in(hsr)));
        // Indiranagar: two 2 BHK rents, too few for a median.
        fixture.add(home(h -> h.rent(2, 60_000).in(indiranagar)));
        fixture.add(home(h -> h.rent(2, 65_000).in(indiranagar)));
        fixture.add(home(h -> {
            h.rent(2, 1_000).in(indiranagar);
            h.status = PropertyStatus.ARCHIVED;
        }));
        index(fixture);

        ResponseEntity<JsonNode> response = nearby(q -> q.queryParam("localitySlug", koramangala));
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("public, max-age=3600");
        JsonNode rows = response.getBody();
        // Koramangala → HSR ≈ 3.6 km, Indiranagar ≈ 5.1 km, Whitefield ≈ 14.1 km.
        // Not itself, not the other city's closer locality, not one without a centroid.
        assertThat(field(rows, "slug")).containsExactly(hsr, indiranagar, whitefield);
        assertThat(field(rows, "urlSlug")).containsExactly("hsr-layout", "indiranagar", "whitefield");
        assertThat(field(rows, "name")).containsExactly("HSR Layout", "Indiranagar", "Whitefield");
        double[] km = StreamSupport.stream(rows.spliterator(), false).mapToDouble(r -> r.path("distanceKm").asDouble())
                .toArray();
        assertThat(km[0]).isBetween(3.0, 4.2);
        assertThat(km[1]).isBetween(4.2, 5.4);
        assertThat(km[2]).isBetween(12.5, 15.0);
        assertThat(field(rows, "liveListings")).containsExactly("4", "2", "0");
        assertThat(rows.get(0).path("medianRent2Bhk").decimalValue()).isEqualByComparingTo("48000");
        assertThat(rows.get(1).path("medianRent2Bhk").isNull()).as("two 2 BHK rents are too few").isTrue();
        assertThat(rows.get(2).path("medianRent2Bhk").isNull()).isTrue();

        assertThat(field(nearby(q -> q.queryParam("localitySlug", koramangala).queryParam("size", 1)).getBody(),
                "slug")).containsExactly(hsr);
        assertThat(nearby(q -> q.queryParam("localitySlug", koramangala).queryParam("size", 0)).getStatusCode()
                .value()).isEqualTo(400);
        assertThat(nearby(q -> q.queryParam("localitySlug", far)).getBody().size())
                .as("a locality without a centroid has no neighbours to measure").isZero();
        assertNoReviewData(rows);
    }

    // -- GET /internal/search/price-stats --------------------------------------------

    @Test
    void priceStatsAreForServicesOnlyAndDescribeComparableHomes() {
        List<Home> fixture = new ArrayList<>();
        for (int price : new int[] { 30_000, 40_000, 50_000, 60_000, 70_000 }) {
            fixture.add(home(h -> h.rent(2, price)));
        }
        fixture.add(home(h -> h.rent(3, 99_000)));
        fixture.add(home(h -> h.rent(2, 10_000).in(hsr)));
        fixture.add(home(h -> h.sale(2, 9_000_000)));
        index(fixture);

        Consumer<UriBuilder> query = q -> q.queryParam("citySlug", city).queryParam("localitySlug", koramangala)
                .queryParam("listingType", "RENT").queryParam("propertyType", "APARTMENT").queryParam("bedrooms", 2);

        assertThat(priceStats(query, null).getStatusCode().value()).isEqualTo(401);
        assertThat(priceStats(query, TestTokens.bearer(TestTokens.user(UUID.randomUUID(), Role.SEEKER)))
                .getStatusCode().value()).isEqualTo(403);

        String service = TestTokens.bearer(TestTokens.service("listing-service"));
        ResponseEntity<JsonNode> response = priceStats(query, service);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        JsonNode body = response.getBody();
        assertThat(body.path("count").asLong()).isEqualTo(5);
        assertThat(body.path("median").decimalValue()).isEqualByComparingTo("50000");
        assertThat(body.path("p10").decimalValue()).isLessThan(new BigDecimal("40000"))
                .isGreaterThanOrEqualTo(new BigDecimal("30000"));
        assertThat(body.path("p90").decimalValue()).isGreaterThan(new BigDecimal("60000"))
                .isLessThanOrEqualTo(new BigDecimal("70000"));

        JsonNode cityWide = priceStats(q -> q.queryParam("citySlug", city).queryParam("listingType", "RENT")
                .queryParam("bedrooms", 2), service).getBody();
        assertThat(cityWide.path("count").asLong()).isEqualTo(6);

        JsonNode none = priceStats(q -> q.queryParam("citySlug", city).queryParam("listingType", "RENT")
                .queryParam("bedrooms", 7), service).getBody();
        assertThat(none.path("count").asLong()).isZero();
        assertThat(none.path("median").isNull()).isTrue();

        assertThat(priceStats(q -> q.queryParam("citySlug", city), service).getStatusCode().value()).isEqualTo(400);
    }

    // -- fixture -----------------------------------------------------------------------

    final class Home {
        UUID id = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        PropertyStatus status = PropertyStatus.ACTIVE;
        ListingType listingType = ListingType.RENT;
        PropertyType propertyType = PropertyType.APARTMENT;
        Short bedrooms = 2;
        long price = 40_000;
        SellerType sellerType = SellerType.OWNER;
        String locality = koramangala;

        Home rent(int bhk, long amount) {
            listingType = ListingType.RENT;
            bedrooms = (short) bhk;
            price = amount;
            return this;
        }

        Home sale(int bhk, long amount) {
            listingType = ListingType.SALE;
            bedrooms = (short) bhk;
            price = amount;
            return this;
        }

        Home in(String localitySlug) {
            locality = localitySlug;
            return this;
        }

        Home seller(SellerType type) {
            sellerType = type;
            return this;
        }

        ListingSnapshot snapshot() {
            Instant now = Instant.now();
            String urlSlug = locality.substring(city.length() + 1);
            return new ListingSnapshot(id, 1L, owner, status, "A home in " + city, "Quiet and bright.",
                    listingType, propertyType, PossessionStatus.READY_TO_MOVE, null, null,
                    Furnishing.SEMI_FURNISHED, List.of(), bedrooms, (short) 2, (short) 1, (short) 3, (short) 10,
                    (short) 5, 900, 1100, BigDecimal.valueOf(price), null, BigDecimal.ZERO, null, null, false,
                    UUID.nameUUIDFromBytes(locality.getBytes()), locality, urlSlug, "Statsville " + n, "Karnataka",
                    "560034", null, 12.93, 77.62, null, false, 0L, 3, "https://img.example/1.jpg", 70, null,
                    status == PropertyStatus.ACTIVE ? now : null, now.plus(Duration.ofDays(60)), now, now,
                    "s7a7" + id.toString().substring(0, 4), null, city, urlSlug, sellerType, null, null, false);
        }
    }

    private Home home(Consumer<Home> change) {
        Home home = new Home();
        change.accept(home);
        return home;
    }

    /** Publishes every home and waits until all the live ones are searchable. */
    private void index(List<Home> homes) {
        for (Home home : homes) {
            ListingSnapshot snapshot = home.snapshot();
            kafka.send(Topics.LISTING, snapshot.id().toString(), codec.write(codec.envelope(
                    EventTypes.LISTING_CHANGED, snapshot.id().toString(), snapshot.version(), snapshot))).join();
        }
        long active = homes.stream().filter(h -> h.status == PropertyStatus.ACTIVE).count();
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(http.get()
                .uri(b -> b.path("/api/v1/search").queryParam("city", city).queryParam("size", 50).build())
                .retrieve().body(JsonNode.class).path("results").path("totalElements").asLong())
                .isEqualTo(active));
    }

    private static long count(List<Home> homes, Predicate<Home> where, ListingType type) {
        return homes.stream().filter(where).filter(h -> h.listingType == type).count();
    }

    private static PlacesClient.Locality locality(String slug, String name, String citySlug, Double lat, Double lon) {
        return new PlacesClient.Locality(slug, slug.substring(citySlug.length() + 1), name, citySlug, lat, lon);
    }

    private ResponseEntity<JsonNode> stats(Consumer<UriBuilder> query) {
        return get("/api/v1/search/stats", query, null);
    }

    private ResponseEntity<JsonNode> nearby(Consumer<UriBuilder> query) {
        return get("/api/v1/search/nearby-localities", query, null);
    }

    private ResponseEntity<JsonNode> priceStats(Consumer<UriBuilder> query, String bearer) {
        return get("/internal/search/price-stats", query, bearer);
    }

    private ResponseEntity<JsonNode> get(String path, Consumer<UriBuilder> query, String bearer) {
        return http.get().uri(b -> {
            query.accept(b.path(path));
            return b.build();
        }).headers(h -> {
            if (bearer != null) {
                h.set(HttpHeaders.AUTHORIZATION, bearer);
            }
        }).retrieve().toEntity(JsonNode.class);
    }

    /** "bedrooms:median:count" per BHK row. */
    private static List<String> rows(JsonNode array) {
        return StreamSupport.stream(array.spliterator(), false)
                .map(r -> r.path("bedrooms").asInt() + ":" + r.path("median").decimalValue().toBigInteger() + ":"
                        + r.path("count").asLong())
                .toList();
    }

    private static List<String> rows(JsonNode array, String keyField) {
        return StreamSupport.stream(array.spliterator(), false)
                .map(r -> r.path(keyField).asString() + ":" + r.path("count").asLong())
                .toList();
    }

    private static List<String> field(JsonNode array, String name) {
        return StreamSupport.stream(array.spliterator(), false).map(r -> r.path(name).asString()).toList();
    }

    /** F-20 minus ratings (DEC-14): nothing review-derived in any response. */
    private static void assertNoReviewData(JsonNode body) {
        String text = body.toString().toLowerCase();
        assertThat(Arrays.asList("review", "rating", "stars")).allSatisfy(word -> assertThat(text).doesNotContain(word));
    }
}
