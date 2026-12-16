package com.nivas.indexing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.math.BigDecimal;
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
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.RestClient;

import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.listing.AddressVisibility;
import com.nivas.contracts.listing.Amenity;
import com.nivas.contracts.listing.Furnishing;
import com.nivas.contracts.listing.ListingType;
import com.nivas.contracts.listing.PossessionStatus;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.contracts.listing.PropertyType;
import com.nivas.contracts.listing.SellerType;
import com.nivas.contracts.listing.TenantPreference;
import com.nivas.messaging.EventCodec;
import com.nivas.search.dto.SearchDtos.PropertySummary;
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
        properties = { "nivas.rate-limit.search.permits=100000",
                // Forces the sitemap buckets feed to page, so the cursor is exercised.
                "nivas.search.sitemap-bucket-page-size=2" })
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

    @Autowired
    com.nivas.places.PlacesClient places;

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
        registerCity(city.toLowerCase(), city);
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

    /** BE2-01: the round-2 snapshot fields are searchable and come back on the card, without the owner. */
    @Test
    void roundTwoFieldsAreSearchableAndReturned() {
        UUID owner = UUID.randomUUID();
        UUID agent = UUID.randomUUID();
        String citySlug = "slugville" + Math.abs(owner.getLeastSignificantBits() % 100000);
        String city = "Slugville" + citySlug.substring("slugville".length());
        String locality = citySlug + "-koramangala";
        ListingSnapshot ownerListing = withRoundTwo(withPrice(snapshot(owner, 1, PropertyStatus.ACTIVE, city),
                new BigDecimal("15400000.00")), "k7m2x9qa", citySlug, locality, "koramangala",
                SellerType.OWNER, AddressVisibility.PRIVATE);
        ListingSnapshot agentListing = withRoundTwo(snapshot(agent, 1, PropertyStatus.ACTIVE, city), "k7m2x9qb",
                citySlug, locality, "koramangala", SellerType.AGENT, AddressVisibility.PUBLIC);
        publish(ownerListing);
        publish(agentListing);
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(idsIn(citySlug)).hasSize(2));

        String body = http.get().uri(b -> b.path("/api/v1/search").queryParam("city", citySlug)
                        .queryParam("sellerType", "OWNER").build())
                .retrieve().body(String.class);
        tools.jackson.databind.JsonNode json = new tools.jackson.databind.ObjectMapper().readTree(body);
        tools.jackson.databind.JsonNode card = json.get("results").get("content").get(0);
        assertThat(json.get("results").get("content").size()).isEqualTo(1);
        assertThat(card.get("id").asString()).isEqualTo(owner.toString());
        assertThat(card.get("ref").asString()).isEqualTo("k7m2x9qa");
        assertThat(card.get("slug").asString())
                .isEqualTo("2-bhk-apartment-for-rent-in-koramangala-" + citySlug);
        assertThat(card.get("citySlug").asString()).isEqualTo(citySlug);
        assertThat(card.get("localitySlug").asString()).isEqualTo(locality);
        assertThat(card.get("localityUrlSlug").asString()).isEqualTo("koramangala");
        assertThat(card.get("sellerType").asString()).isEqualTo("OWNER");
        // The private address is the public projection: 2 decimal places.
        assertThat(card.get("latitude").asDouble()).isEqualTo(12.97);
        assertThat(body).contains("\"price\":15400000,").doesNotContain("E+");
        assertThat(body).doesNotContain("ownerId").doesNotContain(ownerListing.ownerId().toString());

        tools.jackson.databind.JsonNode localities = json.get("facets").get("localities");
        assertThat(localities.get(0).get("key").asString()).isEqualTo(locality);
        assertThat(localities.get(0).get("urlSlug").asString()).isEqualTo("koramangala");
        assertThat(localities.get(0).get("label").asString()).isEqualTo("Koramangala");
        assertThat(localities.get(0).get("count").asLong()).isEqualTo(1);
        assertThat(json.get("priceStats").get("median").asLong()).isEqualTo(15400000L);

        String both = http.get().uri(b -> b.path("/api/v1/search").queryParam("city", citySlug).build())
                .retrieve().body(String.class);
        assertThat(both).doesNotContain(ownerListing.ownerId().toString())
                .doesNotContain(agentListing.ownerId().toString());
        assertThat(idsIn(citySlug, null, "AGENT")).containsExactly(agent.toString());
    }

    /** BE2-01: the city filter takes the slug or the name in any case, with identical results. */
    @Test
    void cityMatchesBySlugOrNameInAnyCase() {
        UUID withSlug = UUID.randomUUID();
        UUID legacy = UUID.randomUUID();
        String citySlug = "nameville" + Math.abs(withSlug.getLeastSignificantBits() % 100000);
        String city = "Nameville" + citySlug.substring("nameville".length());
        publish(withRoundTwo(snapshot(withSlug, 1, PropertyStatus.ACTIVE, city), "k7m2x9qc", citySlug, null, null,
                SellerType.OWNER, AddressVisibility.PUBLIC));
        // From before listing-service sent a city slug: matched by name and by the derived slug.
        publish(snapshot(legacy, 1, PropertyStatus.ACTIVE, city.toLowerCase()));
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(idsIn(citySlug)).hasSize(2));

        List<String> expected = idsIn(citySlug);
        assertThat(idsIn(city)).isEqualTo(expected);
        assertThat(idsIn(city.toUpperCase())).isEqualTo(expected);
        assertThat(search(citySlug).results().content()).allSatisfy(s -> assertThat(s.citySlug()).isEqualTo(citySlug));
    }

    /** BE2-01: with the places directory loaded, every spelling of a city is indexed under one name. */
    @Test
    void everySpellingOfADirectoryCityIsIndexedUnderItsCanonicalName() {
        UUID lower = UUID.randomUUID();
        UUID upper = UUID.randomUUID();
        String citySlug = "spellville" + Math.abs(lower.getLeastSignificantBits() % 100000);
        String name = "Spellville" + citySlug.substring("spellville".length());
        registerCity(citySlug, name);
        publish(snapshot(lower, 1, PropertyStatus.ACTIVE, citySlug));
        publish(snapshot(upper, 1, PropertyStatus.ACTIVE, citySlug.toUpperCase()));
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(idsIn(name)).hasSize(2));

        assertThat(search(name).results().content()).extracting(s -> s.city()).containsOnly(name);
        assertThat(search(citySlug.toUpperCase()).results().content()).hasSize(2);
    }

    /** BE2-02: only active registry cities have a home page; any spelling answers with the canonical city. */
    @Test
    void cityHomeResolvesTheCityOr404s() {
        UUID id = UUID.randomUUID();
        String citySlug = "homeville" + Math.abs(id.getLeastSignificantBits() % 100000);
        String name = "Homeville" + citySlug.substring("homeville".length());
        registerCity(citySlug, name);
        org.mockito.Mockito.when(placements.live(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any())).thenAnswer(call -> new com.nivas.placement.PlacementClient
                        .LivePlacements(call.getArgument(0), call.getArgument(1), List.of(), false));
        publish(snapshot(id, 1, PropertyStatus.ACTIVE, name));
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(idsIn(citySlug)).hasSize(1));

        for (String spelling : List.of(citySlug, citySlug.toUpperCase(), name)) {
            var response = lenient().get().uri("/api/v1/home/{city}", spelling).retrieve()
                    .toEntity(tools.jackson.databind.JsonNode.class);
            assertThat(response.getStatusCode().value()).as(spelling).isEqualTo(200);
            assertThat(response.getHeaders().getCacheControl()).isEqualTo("public, max-age=60, s-maxage=300");
            assertThat(response.getBody().get("city").get("slug").asString()).isEqualTo(citySlug);
            assertThat(response.getBody().get("city").get("name").asString()).isEqualTo(name);
            assertThat(response.getBody().get("sections").valueStream()
                    .filter(section -> "recent".equals(section.get("id").asString()))
                    .flatMap(section -> section.get("listings").valueStream())
                    .map(listing -> listing.get("id").asString())).containsExactly(id.toString());
        }
        // Placement scopes are city slugs, whatever the visitor typed.
        org.mockito.Mockito.verify(placements, org.mockito.Mockito.atLeastOnce())
                .live(com.nivas.placement.PlacementClient.CITY_HOME_HERO, citySlug);

        for (String unknown : List.of("atlantis", "qatown18588")) {
            var response = lenient().get().uri("/api/v1/home/{city}", unknown).retrieve().toEntity(String.class);
            assertThat(response.getStatusCode().value()).as(unknown).isEqualTo(404);
            assertThat(response.getBody()).contains("\"code\":\"city_not_found\"");
        }

        var national = lenient().get().uri("/api/v1/home").retrieve().toEntity(String.class);
        assertThat(national.getStatusCode().value()).isEqualTo(200);
        assertThat(national.getHeaders().getCacheControl()).isEqualTo("public, max-age=60, s-maxage=300");
        assertThat(national.getBody()).contains("\"city\":null");
        var trending = lenient().get().uri("/api/v1/search/trending?city=" + citySlug).retrieve()
                .toEntity(String.class);
        assertThat(trending.getHeaders().getCacheControl()).isEqualTo("public, max-age=60, s-maxage=300");
    }

    /**
     * BE2-02: the controllers set Cache-Control and Spring Security does not
     * overwrite it; a signed-in caller's search is never publicly cacheable.
     */
    @Test
    void cacheHeadersSurviveSecurity() {
        var anonymous = lenient().get().uri("/api/v1/search?city=bengaluru").retrieve().toEntity(String.class);
        assertThat(anonymous.getStatusCode().value()).isEqualTo(200);
        assertThat(anonymous.getHeaders().get("Cache-Control")).containsExactly("public, max-age=30");
        assertThat(anonymous.getHeaders().getPragma()).isNull();

        var signedIn = lenient().get().uri("/api/v1/search?city=bengaluru")
                .header("Authorization", com.nivas.testsupport.TestTokens.bearer(com.nivas.testsupport.TestTokens
                        .user(UUID.randomUUID(), com.nivas.contracts.identity.Role.SEEKER)))
                .retrieve().toEntity(String.class);
        assertThat(signedIn.getStatusCode().value()).isEqualTo(200);
        assertThat(signedIn.getHeaders().get("Cache-Control")).containsExactly("private, no-store");

        var similar = lenient().get().uri("/api/v1/properties/{id}/similar", UUID.randomUUID()).retrieve()
                .toEntity(String.class);
        assertThat(similar.getStatusCode().value()).isEqualTo(200);
        assertThat(similar.getHeaders().get("Cache-Control")).containsExactly("public, max-age=300");
    }

    /**
     * BE2-17 (F-05): similar homes are live listings of the same city and
     * listing type, never the listing itself; at most 12.
     */
    @Test
    void similarHomesStayInTheCityAndListingType() {
        UUID viewed = UUID.randomUUID();
        String city = "Similarville" + Math.abs(viewed.getLeastSignificantBits() % 100000);
        String elsewhere = "Otherville" + Math.abs(viewed.getLeastSignificantBits() % 100000);
        publish(snapshot(viewed, 1, PropertyStatus.ACTIVE, city));
        List<String> alike = new java.util.ArrayList<>();
        for (int i = 0; i < 14; i++) {
            UUID id = UUID.randomUUID();
            alike.add(id.toString());
            publish(snapshot(id, 1, PropertyStatus.ACTIVE, city));
        }
        // Same words in the title, but the wrong city, listing type or status.
        ListingSnapshot otherCity = snapshot(UUID.randomUUID(), 1, PropertyStatus.ACTIVE, elsewhere);
        ListingSnapshot forSale = commercial(snapshot(UUID.randomUUID(), 1, PropertyStatus.ACTIVE, city),
                PropertyType.APARTMENT, ListingType.SALE, new BigDecimal("9000000"));
        UUID archived = UUID.randomUUID();
        publish(retitled(otherCity, "Bright 2 BHK in " + city));
        publish(forSale);
        publish(snapshot(archived, 1, PropertyStatus.ACTIVE, city));
        publish(snapshot(archived, 2, PropertyStatus.ARCHIVED, city));
        // Wait for the settled index, not a count: the city ends with 16 live listings (the viewed one, the 14
        // alike and the sale), and a bare count of 15 could match mid-indexing or never at all.
        List<String> live = new java.util.ArrayList<>(alike);
        live.add(viewed.toString());
        live.add(String.valueOf(forSale.id()));
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(idsIn(city)).containsExactlyInAnyOrderElementsOf(live));
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(idsIn(elsewhere)).hasSize(1));

        var capped = http.get().uri("/api/v1/properties/{id}/similar?size=12", viewed)
                .retrieve().toEntity(PropertySummary[].class);
        assertThat(capped.getHeaders().get("Cache-Control")).containsExactly("public, max-age=300");
        List<String> ids = java.util.Arrays.stream(capped.getBody()).map(PropertySummary::id).toList();
        assertThat(ids).hasSize(12).doesNotHaveDuplicates().isSubsetOf(alike);
        assertThat(capped.getBody()).allSatisfy(card -> {
            assertThat(card.city()).isEqualTo(city);
            assertThat(card.listingType()).isEqualTo("RENT");
        });

        var unbounded = http.get().uri("/api/v1/properties/{id}/similar?size=12", viewed)
                .retrieve().body(PropertySummary[].class);
        assertThat(unbounded).extracting(PropertySummary::id).doesNotContain(viewed.toString(),
                otherCity.id().toString(), forSale.id().toString(), archived.toString());
        assertThat(http.get().uri("/api/v1/properties/{id}/similar?size=3", viewed)
                .retrieve().body(PropertySummary[].class)).hasSize(3);
        assertThat(http.get().uri("/api/v1/properties/{id}/similar", viewed)
                .retrieve().body(PropertySummary[].class)).hasSize(6);

        // A listing that is no longer live, or was never indexed, has none.
        assertThat(http.get().uri("/api/v1/properties/{id}/similar", archived)
                .retrieve().body(PropertySummary[].class)).isEmpty();
        assertThat(http.get().uri("/api/v1/properties/{id}/similar", UUID.randomUUID())
                .retrieve().body(PropertySummary[].class)).isEmpty();

        for (String bad : List.of("0", "-1", "many")) {
            var response = lenient().get().uri("/api/v1/properties/{id}/similar?size={size}", viewed, bad)
                    .retrieve().toEntity(String.class);
            assertThat(response.getStatusCode().value()).as(bad).isEqualTo(400);
            assertThat(response.getBody()).as(bad).contains("\"code\":\"invalid_parameter\"");
        }
    }

    /**
     * DEC-45 (awaiting the tech director's ruling): a size above 12 is capped,
     * not refused. Kept apart so a contrary ruling changes only this test.
     */
    @Test
    void similarSizeAboveTwelveIsCapped() {
        UUID viewed = UUID.randomUUID();
        String city = "Capville" + Math.abs(viewed.getLeastSignificantBits() % 100000);
        publish(snapshot(viewed, 1, PropertyStatus.ACTIVE, city));
        List<String> alike = new java.util.ArrayList<>();
        for (int i = 0; i < 13; i++) {
            UUID id = UUID.randomUUID();
            alike.add(id.toString());
            publish(snapshot(id, 1, PropertyStatus.ACTIVE, city));
        }
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(idsIn(city)).hasSize(14));

        for (String size : List.of("13", "50")) {
            var response = http.get().uri("/api/v1/properties/{id}/similar?size={size}", viewed, size)
                    .retrieve().toEntity(PropertySummary[].class);
            assertThat(response.getStatusCode().value()).as(size).isEqualTo(200);
            assertThat(response.getBody()).as(size).hasSize(12)
                    .extracting(PropertySummary::id).isSubsetOf(alike);
        }
    }

    private static ListingSnapshot retitled(ListingSnapshot s, String title) {
        return new ListingSnapshot(s.id(), s.version(), s.ownerId(), s.status(), title, s.description(),
                s.listingType(), s.propertyType(), s.possessionStatus(), s.tenantPreference(), s.facing(),
                s.furnishing(), s.amenities(), s.bedrooms(), s.bathrooms(), s.balconies(), s.floorNumber(),
                s.totalFloors(), s.ageYears(), s.carpetAreaSqft(), s.builtUpAreaSqft(), s.price(), s.pricePerSqft(),
                s.priceDropPercent(), s.maintenanceMonthly(), s.securityDeposit(), s.priceNegotiable(),
                s.localityId(), s.localitySlug(), s.localityName(), s.city(), s.state(), s.pincode(),
                s.addressLine(), s.latitude(), s.longitude(), s.reraId(), s.verified(), s.viewCount(),
                s.imageCount(), s.coverImageUrl(), s.qualityScore(), s.availableFrom(), s.publishedAt(),
                s.expiresAt(), s.createdAt(), s.updatedAt());
    }

    /** BE2-02: stable error codes the web branches on. */
    @Test
    void searchErrorsCarryTheirOwnCodes() {
        Map<String, String> cases = new java.util.LinkedHashMap<>();
        cases.put("page=1000&size=20", "result_window_exceeded");
        cases.put("page=10000&size=1", "result_window_exceeded");
        cases.put("minPrice=50000&maxPrice=1000", "invalid_parameter");
        cases.put("bedrooms=-1", "invalid_parameter");
        cases.put("minAreaSqft=900&maxAreaSqft=100", "invalid_parameter");
        cases.put("listingType=CASTLE", "invalid_parameter");
        cases.put("size=500", "invalid_parameter");
        cases.put("topLeftLat=12&topLeftLon=77&bottomRightLat=13&bottomRightLon=78", "invalid_parameter");
        cases.forEach((query, code) -> {
            var response = lenient().get().uri("/api/v1/search?" + query).retrieve().toEntity(String.class);
            assertThat(response.getStatusCode().value()).as(query).isEqualTo(400);
            assertThat(response.getBody()).as(query).contains("\"code\":\"" + code + "\"");
        });
        var equal = lenient().get().uri("/api/v1/search?minPrice=1000&maxPrice=1000").retrieve()
                .toEntity(String.class);
        assertThat(equal.getStatusCode().value()).isEqualTo(200);
    }

    /**
     * BE2-03, §3.4 as the web reads it (fe1): buckets are leaves only, so a
     * city's count is the sum of its buckets and a locality's the sum of its
     * own; {@code localitySlug: null} is only listings with no locality, never a
     * roll-up of the city.
     */
    @Test
    void sitemapBucketsHaveNoRollUpsAndNullLocalityMeansNoLocality() {
        UUID seed = UUID.randomUUID();
        String citySlug = "leafville" + Math.abs(seed.getLeastSignificantBits() % 100000);
        String city = "Leafville" + citySlug.substring("leafville".length());
        String koramangala = citySlug + "-koramangala";
        String indiranagar = citySlug + "-indiranagar";
        // Three listings alike in every bucket key except the locality.
        publish(withRoundTwo(snapshot(UUID.randomUUID(), 1, PropertyStatus.ACTIVE, city), "l0000001", citySlug,
                koramangala, "koramangala", SellerType.OWNER, AddressVisibility.PUBLIC));
        publish(withRoundTwo(snapshot(UUID.randomUUID(), 1, PropertyStatus.ACTIVE, city), "l0000002", citySlug,
                koramangala, "koramangala", SellerType.OWNER, AddressVisibility.PUBLIC));
        publish(withRoundTwo(snapshot(UUID.randomUUID(), 1, PropertyStatus.ACTIVE, city), "l0000003", citySlug,
                indiranagar, "indiranagar", SellerType.OWNER, AddressVisibility.PUBLIC));
        publish(withRoundTwo(snapshot(UUID.randomUUID(), 1, PropertyStatus.ACTIVE, city), "l0000004", citySlug,
                null, null, SellerType.OWNER, AddressVisibility.PUBLIC));
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(idsIn(citySlug)).hasSize(4));

        List<tools.jackson.databind.JsonNode> mine = bucketsFor(citySlug);
        assertThat(mine).hasSize(3);
        assertThat(mine.stream().mapToLong(b -> b.get("count").asLong()).sum()).isEqualTo(4);
        java.util.Map<String, Long> byLocality = new java.util.HashMap<>();
        for (tools.jackson.databind.JsonNode bucket : mine) {
            String locality = bucket.get("localitySlug").isNull() ? "(none)" : bucket.get("localitySlug").asString();
            assertThat(byLocality.put(locality, bucket.get("count").asLong())).as(locality).isNull();
        }
        assertThat(byLocality).containsExactlyInAnyOrderEntriesOf(
                java.util.Map.of(koramangala, 2L, indiranagar, 1L, "(none)", 1L));
    }

    /** BE2-03: every ACTIVE listing is in exactly one bucket, and paging visits each bucket once. */
    @Test
    void sitemapBucketsCoverEveryActiveListingOnce() {
        UUID first = UUID.randomUUID();
        String citySlug = "bucketville" + Math.abs(first.getLeastSignificantBits() % 100000);
        String city = "Bucketville" + citySlug.substring("bucketville".length());
        String locality = citySlug + "-koramangala";
        UUID second = UUID.randomUUID();
        UUID agent = UUID.randomUUID();
        UUID office = UUID.randomUUID();
        UUID shop = UUID.randomUUID();
        publish(withRoundTwo(withPrice(snapshot(first, 1, PropertyStatus.ACTIVE, city), new BigDecimal("42000")),
                "b0000001", citySlug, locality, "koramangala", SellerType.OWNER, AddressVisibility.PUBLIC));
        publish(withRoundTwo(withPrice(snapshot(second, 1, PropertyStatus.ACTIVE, city), new BigDecimal("40000")),
                "b0000002", citySlug, locality, "koramangala", SellerType.OWNER, AddressVisibility.PUBLIC));
        publish(withRoundTwo(snapshot(agent, 1, PropertyStatus.ACTIVE, city),
                "b0000003", citySlug, locality, "koramangala", SellerType.AGENT, AddressVisibility.PUBLIC));
        publish(withRoundTwo(commercial(snapshot(office, 1, PropertyStatus.ACTIVE, city), PropertyType.OFFICE,
                ListingType.RENT, new BigDecimal("180000")), "b0000004", citySlug, null, null, SellerType.AGENT,
                AddressVisibility.PUBLIC));
        publish(withRoundTwo(commercial(snapshot(shop, 1, PropertyStatus.ACTIVE, city), PropertyType.SHOP,
                ListingType.SALE, new BigDecimal("9500000")), "b0000005", citySlug, null, null, SellerType.OWNER,
                AddressVisibility.PUBLIC));
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(idsIn(citySlug)).hasSize(5));

        List<tools.jackson.databind.JsonNode> mine = bucketsFor(citySlug);
        assertThat(mine.stream().mapToLong(b -> b.get("count").asLong()).sum()).isEqualTo(5);
        assertThat(mine).hasSize(4);
        tools.jackson.databind.JsonNode owners = mine.stream()
                .filter(b -> "OWNER".equals(b.get("sellerType").asString())
                        && "APARTMENT".equals(b.get("propertyType").asString()))
                .findFirst().orElseThrow();
        assertThat(owners.get("count").asLong()).isEqualTo(2);
        assertThat(owners.get("minPrice").toString()).isEqualTo("40000");
        assertThat(owners.get("bedrooms").asInt()).isEqualTo(2);
        assertThat(owners.get("localitySlug").asString()).isEqualTo(locality);
        assertThat(owners.get("localityUrlSlug").asString()).isEqualTo("koramangala");
        assertThat(owners.get("listingType").asString()).isEqualTo("RENT");
        assertThat(owners.get("lastModified").asString()).endsWith("Z");
        assertThat(mine).anySatisfy(b -> {
            assertThat(b.get("sellerType").asString()).isEqualTo("AGENT");
            assertThat(b.get("propertyType").asString()).isEqualTo("APARTMENT");
            assertThat(b.get("count").asLong()).isEqualTo(1);
        });
        assertThat(mine).anySatisfy(b -> {
            assertThat(b.get("propertyType").asString()).isEqualTo("OFFICE");
            assertThat(b.get("localitySlug").isNull()).isTrue();
            assertThat(b.get("localityUrlSlug").isNull()).isTrue();
            assertThat(b.get("minPrice").toString()).isEqualTo("180000");
        });
        assertThat(mine).anySatisfy(b -> assertThat(b.get("propertyType").asString()).isEqualTo("SHOP"));

        // A closed listing's bucket drops after its snapshot.
        publish(withRoundTwo(snapshot(agent, 2, PropertyStatus.RENTED, city),
                "b0000003", citySlug, locality, "koramangala", SellerType.AGENT, AddressVisibility.PUBLIC));
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(bucketsFor(citySlug)).hasSize(3)
                .noneSatisfy(b -> assertThat(b.get("sellerType").asString()).isEqualTo("AGENT")
                        .satisfies(x -> assertThat(b.get("propertyType").asString()).isEqualTo("APARTMENT"))));

        var bad = lenient().get().uri("/api/v1/seo/sitemap/buckets?after=not-a-cursor").retrieve()
                .toEntity(String.class);
        assertThat(bad.getStatusCode().value()).isEqualTo(400);
        assertThat(bad.getBody()).contains("\"code\":\"invalid_parameter\"");
    }

    /** Walks the whole feed, checking headers, page size and that no bucket repeats. */
    private List<tools.jackson.databind.JsonNode> bucketsFor(String citySlug) {
        List<tools.jackson.databind.JsonNode> mine = new java.util.ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        String after = null;
        int pages = 0;
        do {
            String cursor = after;
            var response = lenient().get().uri(b -> {
                b.path("/api/v1/seo/sitemap/buckets");
                if (cursor != null) {
                    b.queryParam("after", cursor);
                }
                return b.build();
            }).retrieve().toEntity(tools.jackson.databind.JsonNode.class);
            assertThat(response.getStatusCode().value()).isEqualTo(200);
            assertThat(response.getHeaders().getCacheControl()).isEqualTo("public, max-age=900");
            tools.jackson.databind.JsonNode page = response.getBody();
            assertThat(page.get("buckets").size()).isLessThanOrEqualTo(2);
            for (tools.jackson.databind.JsonNode bucket : page.get("buckets")) {
                String key = java.util.stream.Stream.of("listingType", "propertyType", "bedrooms", "sellerType",
                        "citySlug", "localitySlug").map(k -> bucket.get(k).toString())
                        .collect(java.util.stream.Collectors.joining("|"));
                assertThat(seen.add(key)).as("bucket %s seen twice", key).isTrue();
                if (citySlug.equals(bucket.get("citySlug").asString())) {
                    mine.add(bucket);
                }
            }
            after = page.get("after").isNull() ? null : page.get("after").asString();
            assertThat(++pages).isLessThan(500);
        } while (after != null);
        return mine;
    }

    private static ListingSnapshot commercial(ListingSnapshot s, PropertyType type, ListingType listingType,
            BigDecimal price) {
        return new ListingSnapshot(s.id(), s.version(), s.ownerId(), s.status(), s.title(), s.description(),
                listingType, type, s.possessionStatus(), null, s.facing(),
                null, s.amenities(), null, s.bathrooms(), null, s.floorNumber(),
                s.totalFloors(), s.ageYears(), s.carpetAreaSqft(), s.builtUpAreaSqft(), price, s.pricePerSqft(),
                s.priceDropPercent(), s.maintenanceMonthly(), s.securityDeposit(), s.priceNegotiable(),
                s.localityId(), s.localitySlug(), s.localityName(), s.city(), s.state(), s.pincode(),
                s.addressLine(), s.latitude(), s.longitude(), s.reraId(), s.verified(), s.viewCount(),
                s.imageCount(), s.coverImageUrl(), s.qualityScore(), s.availableFrom(), s.publishedAt(),
                s.expiresAt(), s.createdAt(), s.updatedAt());
    }

    private RestClient lenient() {
        return RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> { }).build();
    }

    /** Cities known to the places directory in this context; tests add theirs. */
    private static final java.util.Map<String, String> REGISTERED = new java.util.concurrent.ConcurrentHashMap<>();

    private void registerCity(String slug, String name) {
        REGISTERED.put(slug, name);
        places.replace(new com.nivas.places.PlacesClient.Directory(REGISTERED.size(),
                REGISTERED.entrySet().stream()
                        .map(e -> new com.nivas.places.PlacesClient.City(e.getKey(), e.getValue(), "Karnataka", true))
                        .toList(),
                List.of()));
    }

    private List<String> idsIn(String city, String tenantPreference, String sellerType) {
        return http.get().uri(b -> {
            b.path("/api/v1/search").queryParam("city", city);
            if (tenantPreference != null) {
                b.queryParam("tenantPreference", tenantPreference);
            }
            if (sellerType != null) {
                b.queryParam("sellerType", sellerType);
            }
            return b.build();
        }).retrieve().body(SearchResponse.class).results().content().stream().map(s -> s.id()).toList();
    }

    static ListingSnapshot withRoundTwo(ListingSnapshot s, String ref, String citySlug, String localitySlug,
            String localityUrlSlug, SellerType sellerType, AddressVisibility visibility) {
        return new ListingSnapshot(s.id(), s.version(), s.ownerId(), s.status(), s.title(), s.description(),
                s.listingType(), s.propertyType(), s.possessionStatus(), s.tenantPreference(), s.facing(),
                s.furnishing(), s.amenities(), s.bedrooms(), s.bathrooms(), s.balconies(), s.floorNumber(),
                s.totalFloors(), s.ageYears(), s.carpetAreaSqft(), s.builtUpAreaSqft(), s.price(), s.pricePerSqft(),
                s.priceDropPercent(), s.maintenanceMonthly(), s.securityDeposit(), s.priceNegotiable(),
                localitySlug == null ? null : UUID.nameUUIDFromBytes(localitySlug.getBytes()), localitySlug,
                localitySlug == null ? null : "Koramangala", s.city(), s.state(), s.pincode(),
                "12 Main Road", 12.9716, 77.5946, s.reraId(), s.verified(), s.viewCount(),
                s.imageCount(), s.coverImageUrl(), s.qualityScore(), s.availableFrom(), s.publishedAt(),
                s.expiresAt(), s.createdAt(), s.updatedAt(),
                ref, com.nivas.common.Slugs.listingSlug(s.bedrooms(), s.propertyType(), s.listingType(),
                        localityUrlSlug, citySlug),
                citySlug, localityUrlSlug, sellerType, visibility, null, false);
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
