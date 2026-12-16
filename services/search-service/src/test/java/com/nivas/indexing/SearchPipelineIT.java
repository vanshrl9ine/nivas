package com.nivas.indexing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.RestClient;

import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.listing.Amenity;
import com.nivas.contracts.listing.Furnishing;
import com.nivas.contracts.listing.ListingType;
import com.nivas.contracts.listing.PossessionStatus;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.contracts.listing.PropertyType;
import com.nivas.contracts.listing.TenantPreference;
import com.nivas.messaging.EventCodec;
import com.nivas.search.dto.SearchDtos.SearchResponse;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;

/**
 * The whole read path with real Kafka, Elasticsearch and Redis: a snapshot on
 * the listing topic becomes searchable; a later non-ACTIVE snapshot hides it;
 * and a stale ACTIVE snapshot replayed afterwards does <em>not</em> bring it
 * back — the tombstone keeps the version that rejects it.
 *
 * <p>Each test uses its own made-up city, so listings from other tests (or
 * earlier runs against a reused container) cannot leak into the assertions —
 * the flake the monolith's pipeline test suffered from.
 */
// The tests poll search while waiting for indexing, all from one address, so
// the per-IP limit (60 a minute) is spent by whichever tests run first and the
// rest would get 429s depending on order and speed. The limiter is not what
// this class tests, so it gets a budget the polling cannot exhaust.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "nivas.rate-limit.search.permits=100000")
@Import({ Containers.Elasticsearch.class, Containers.Kafka.class, Containers.Redis.class })
@ActiveProfiles("test")
@RequiresDocker
class SearchPipelineIT {

    /** Monetization is not running here; home-page tests say who holds the slots. */
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.nivas.placement.PlacementClient placements;

    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    @LocalServerPort
    int port;

    @Autowired
    KafkaTemplate<String, String> kafka;

    @Autowired
    EventCodec codec;

    RestClient http;

    @BeforeEach
    void client() {
        http = RestClient.builder().baseUrl("http://localhost:" + port).build();
    }

    @Test
    void snapshotsDriveVisibilityAndStaleReplaysCannotResurrect() {
        UUID id = UUID.randomUUID();
        String city = "Testville" + Math.abs(id.getLeastSignificantBits() % 100000);

        publish(snapshot(id, 3, PropertyStatus.ACTIVE, city));
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(idsIn(city)).containsExactly(id.toString()));

        publish(snapshot(id, 4, PropertyStatus.ARCHIVED, city));
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(idsIn(city)).isEmpty());

        // A retry of the old ACTIVE version arriving late. With a delete instead
        // of a tombstone this would re-create the document.
        publish(snapshot(id, 3, PropertyStatus.ACTIVE, city));
        // Then a marker event, so we know the stale one has been processed.
        UUID marker = UUID.randomUUID();
        publish(snapshot(marker, 1, PropertyStatus.ACTIVE, city));
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(idsIn(city)).containsExactly(marker.toString()));
    }

    @Test
    void editsReplaceTheDocument() {
        UUID id = UUID.randomUUID();
        String city = "Editville" + Math.abs(id.getLeastSignificantBits() % 100000);

        publish(snapshot(id, 1, PropertyStatus.ACTIVE, city));
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(idsIn(city)).containsExactly(id.toString()));

        ListingSnapshot cheaper = withPrice(snapshot(id, 2, PropertyStatus.ACTIVE, city), new BigDecimal("30000"));
        publish(cheaper);
        await().atMost(TIMEOUT).untilAsserted(() -> {
            SearchResponse response = search(city);
            assertThat(response.results().content()).singleElement()
                    .satisfies(s -> assertThat(s.price()).isEqualByComparingTo("30000"));
        });
    }

    /** API-10: a rental that states no tenant preference is open to anyone. */
    @Test
    void aRentalWithNoTenantPreferenceMatchesEveryPreference() {
        UUID open = UUID.randomUUID();
        UUID families = UUID.randomUUID();
        String city = "Tenantville" + Math.abs(open.getLeastSignificantBits() % 100000);
        publish(snapshot(open, 1, PropertyStatus.ACTIVE, city));
        publish(withTenantPreference(snapshot(families, 1, PropertyStatus.ACTIVE, city), TenantPreference.FAMILY));
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(idsIn(city)).hasSize(2));

        assertThat(idsIn(city, "BACHELORS")).containsExactly(open.toString());
        assertThat(idsIn(city, "FAMILY")).containsExactlyInAnyOrder(open.toString(), families.toString());
        assertThat(idsIn(city, "ANY")).containsExactlyInAnyOrder(open.toString(), families.toString());
    }

    /** API-16: results show the city as the seller wrote it; filters and type-ahead stay case-blind. */
    @Test
    void resultsKeepTheCitysOwnSpelling() {
        UUID id = UUID.randomUUID();
        String city = "CaseVille" + Math.abs(id.getLeastSignificantBits() % 100000);
        publish(snapshot(id, 1, PropertyStatus.ACTIVE, city));
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(idsIn(city.toUpperCase())).containsExactly(id.toString()));

        assertThat(search(city.toLowerCase()).results().content()).singleElement()
                .satisfies(s -> assertThat(s.city()).isEqualTo(city));
        String suggestions = http.get().uri(b -> b.path("/api/v1/search/suggest").queryParam("q", "Bright 2")
                        .queryParam("city", city.toLowerCase()).build())
                .retrieve().body(String.class);
        assertThat(suggestions).contains(id.toString());
        String unscoped = http.get().uri(b -> b.path("/api/v1/search/suggest").queryParam("q", city).build())
                .retrieve().body(String.class);
        assertThat(unscoped).contains(id.toString());
    }

    /** API-19: on a takeover page the advertiser is not repeated in the organic rail. */
    @Test
    void aTakeoverIsNotRepeatedInTheAlsoHereRail() {
        UUID advertiser = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        String city = "Takeoverville" + Math.abs(advertiser.getLeastSignificantBits() % 100000);
        org.mockito.Mockito.when(placements.live(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString())).thenAnswer(call -> new com.nivas.placement.PlacementClient
                        .LivePlacements(call.getArgument(0), call.getArgument(1),
                                com.nivas.placement.PlacementClient.CITY_HOME_HERO.equals(call.getArgument(0))
                                        ? List.of(advertiser) : List.of(),
                                com.nivas.placement.PlacementClient.CITY_HOME_HERO.equals(call.getArgument(0))));
        publish(snapshot(other, 1, PropertyStatus.ACTIVE, city));
        publish(snapshot(advertiser, 1, PropertyStatus.ACTIVE, city));
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(idsIn(city)).hasSize(2));

        tools.jackson.databind.JsonNode page = http.get().uri("/api/v1/home/{city}", city.toLowerCase())
                .retrieve().body(tools.jackson.databind.JsonNode.class);
        assertThat(page.get("sections").valueStream().map(section -> section.get("id").asString()))
                .containsExactly("takeover", "also-here");
        assertThat(page.get("sections").get(0).get("listings").valueStream().map(l -> l.get("id").asString()))
                .containsExactly(advertiser.toString());
        assertThat(page.get("sections").get(1).get("listings").valueStream().map(l -> l.get("id").asString()))
                .containsExactly(other.toString());
    }

    /** API-12: bad geo boxes and pages past the result window are the caller's mistake. */
    @Test
    void impossibleGeoBoxesAndDeepPagesAreBadRequests() {
        RestClient lenient = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> { }).build();
        for (String query : List.of(
                "topLeftLat=12&topLeftLon=77&bottomRightLat=13&bottomRightLon=78",
                "topLeftLat=200&topLeftLon=77&bottomRightLat=13&bottomRightLon=78",
                "topLeftLat=13&topLeftLon=77",
                "page=500&size=100",
                "page=1000000",
                "lat=12.9&lon=77.6")) {
            var response = lenient.get().uri("/api/v1/search?" + query).retrieve().toEntity(String.class);
            assertThat(response.getStatusCode().value()).as("%s -> %s", query, response.getBody()).isEqualTo(400);
            assertThat(response.getBody()).contains("\"code\"");
        }
        var lastPage = lenient.get().uri("/api/v1/search?page=99&size=100").retrieve().toEntity(String.class);
        assertThat(lastPage.getStatusCode().value()).isEqualTo(200);
    }

    private List<String> idsIn(String city) {
        return search(city).results().content().stream().map(s -> s.id()).toList();
    }

    private SearchResponse search(String city) {
        return http.get().uri(b -> b.path("/api/v1/search").queryParam("city", city).build())
                .retrieve().body(SearchResponse.class);
    }

    private List<String> idsIn(String city, String tenantPreference) {
        return http.get().uri(b -> b.path("/api/v1/search").queryParam("city", city)
                        .queryParam("tenantPreference", tenantPreference).build())
                .retrieve().body(SearchResponse.class).results().content().stream().map(s -> s.id()).toList();
    }

    private static ListingSnapshot withTenantPreference(ListingSnapshot s, TenantPreference preference) {
        return new ListingSnapshot(s.id(), s.version(), s.ownerId(), s.status(), s.title(), s.description(),
                s.listingType(), s.propertyType(), s.possessionStatus(), preference, s.facing(),
                s.furnishing(), s.amenities(), s.bedrooms(), s.bathrooms(), s.balconies(), s.floorNumber(),
                s.totalFloors(), s.ageYears(), s.carpetAreaSqft(), s.builtUpAreaSqft(), s.price(), s.pricePerSqft(),
                s.priceDropPercent(), s.maintenanceMonthly(), s.securityDeposit(), s.priceNegotiable(),
                s.localityId(), s.localitySlug(), s.localityName(), s.city(), s.state(), s.pincode(),
                s.addressLine(), s.latitude(), s.longitude(), s.reraId(), s.verified(), s.viewCount(),
                s.imageCount(), s.coverImageUrl(), s.qualityScore(), s.availableFrom(), s.publishedAt(),
                s.expiresAt(), s.createdAt(), s.updatedAt());
    }

    private void publish(ListingSnapshot snapshot) {
        var envelope = codec.envelope(EventTypes.LISTING_CHANGED, snapshot.id().toString(), snapshot.version(),
                snapshot);
        kafka.send(Topics.LISTING, snapshot.id().toString(), codec.write(envelope)).join();
    }

    static ListingSnapshot snapshot(UUID id, long version, PropertyStatus status, String city) {
        Instant now = Instant.now();
        return new ListingSnapshot(id, version, UUID.randomUUID(), status,
                "Bright 2 BHK in " + city, "Sunny, quiet, close to the metro.", ListingType.RENT,
                PropertyType.APARTMENT, PossessionStatus.READY_TO_MOVE, null, null, Furnishing.SEMI_FURNISHED,
                List.of(Amenity.LIFT, Amenity.PARKING),
                (short) 2, (short) 2, (short) 1, (short) 3, (short) 10, (short) 5, 900, 1100,
                new BigDecimal("40000"), new BigDecimal("44.44"), BigDecimal.ZERO, null, null, true,
                null, null, null, city, "Karnataka", "560001", null, 12.97, 77.59,
                null, false, 0L, 3, "https://img.example/1.jpg", 70,
                null, status == PropertyStatus.ACTIVE ? now : null, now.plus(Duration.ofDays(60)), now, now);
    }

    private static ListingSnapshot withPrice(ListingSnapshot s, BigDecimal price) {
        return new ListingSnapshot(s.id(), s.version(), s.ownerId(), s.status(), s.title(), s.description(),
                s.listingType(), s.propertyType(), s.possessionStatus(), s.tenantPreference(), s.facing(),
                s.furnishing(), s.amenities(), s.bedrooms(), s.bathrooms(), s.balconies(), s.floorNumber(),
                s.totalFloors(), s.ageYears(), s.carpetAreaSqft(), s.builtUpAreaSqft(), price, s.pricePerSqft(),
                s.priceDropPercent(), s.maintenanceMonthly(), s.securityDeposit(), s.priceNegotiable(),
                s.localityId(), s.localitySlug(), s.localityName(), s.city(), s.state(), s.pincode(),
                s.addressLine(), s.latitude(), s.longitude(), s.reraId(), s.verified(), s.viewCount(),
                s.imageCount(), s.coverImageUrl(), s.qualityScore(), s.availableFrom(), s.publishedAt(),
                s.expiresAt(), s.createdAt(), s.updatedAt());
    }
}
