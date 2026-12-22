package com.nivas.indexing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cache.CacheManager;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.RestClient;

import com.nivas.config.CacheNames;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.listing.AddressVisibility;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.contracts.listing.SellerType;
import com.nivas.messaging.EventCodec;
import com.nivas.places.PlacesClient;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;

import tools.jackson.databind.JsonNode;

/**
 * {@code GET /api/v1/search/suggest} over real Elasticsearch and Redis: the
 * places beside the completions, with their live counts, and a city given by a
 * slug of two words or an alias.
 *
 * <p>Each test has its own made-up city, with letters rather than digits in its
 * name so that a typo in it reads like one.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({ Containers.Elasticsearch.class, Containers.Kafka.class, Containers.Redis.class })
@ActiveProfiles("test")
@RequiresDocker
class SuggestIT {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    @LocalServerPort
    int port;

    @Autowired
    KafkaTemplate<String, String> kafka;

    @Autowired
    EventCodec codec;

    @Autowired
    PlacesClient places;

    @Autowired
    CacheManager caches;

    @Autowired
    ScheduledTaskHolder scheduled;

    private RestClient http;
    private String tag;
    private String cityName;
    private String citySlug;
    private String alias;
    private String localityName;
    private String localitySlug;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port).build();
        tag = UUID.randomUUID().toString().replaceAll("[^a-f]", "") + "xyzw";
        cityName = "Navi Sug" + tag;
        citySlug = "navi-sug" + tag;
        alias = "old" + tag;
        localityName = "Kora" + tag;
        localitySlug = citySlug + "-kora" + tag;

        PlacesClient.Directory current = places.cached().orElse(new PlacesClient.Directory(0, null, null));
        List<PlacesClient.City> cities = new ArrayList<>(current.cities());
        cities.add(new PlacesClient.City(citySlug, cityName, "Karnataka", true));
        List<PlacesClient.Locality> localities = new ArrayList<>(current.localities());
        localities.add(new PlacesClient.Locality(localitySlug, "kora" + tag, localityName, citySlug, null, null));
        List<PlacesClient.Alias> aliases = new ArrayList<>(current.aliases());
        aliases.add(new PlacesClient.Alias(alias, citySlug));
        places.replace(new PlacesClient.Directory(current.version() + 1, cities, localities, aliases));
        clearCaches();
    }

    /** Other tests' cities must be able to enter the cached scope. */
    @AfterEach
    void clearCaches() {
        caches.getCache(CacheNames.LOCALITIES).clear();
        caches.getCache(CacheNames.PLACE_COUNTS).clear();
    }

    /** Typing never loads the directory, so a start before listing-service must be made good without it. */
    @Test
    void theDirectoryIsReloadedInTheBackground() {
        assertThat(scheduled.getScheduledTasks())
                .anySatisfy(task -> assertThat(task.toString()).endsWith("PlacesClient.warmUp"));
    }

    @Test
    void placesCarryTheContractFieldsAndLiveCounts() {
        publish(listing(PropertyStatus.ACTIVE, localitySlug));
        publish(listing(PropertyStatus.ACTIVE, localitySlug));
        publish(listing(PropertyStatus.ACTIVE, null));
        publish(listing(PropertyStatus.SOLD, localitySlug));
        awaitLive(3);

        JsonNode locality = suggest("2 bhk in kora" + tag, null).get("places");
        assertThat(locality.toString()).isEqualTo("[{\"type\":\"LOCALITY\",\"name\":\"" + localityName
                + "\",\"city\":\"" + cityName + "\",\"citySlug\":\"" + citySlug + "\",\"localitySlug\":\""
                + localitySlug + "\",\"localityUrlSlug\":\"kora" + tag + "\",\"listings\":2}]");

        // The counts were cached above; this reads them back from Redis.
        assertThat(caches.getCache(CacheNames.PLACE_COUNTS).get("suggest-place-counts")).isNotNull();
        JsonNode city = suggest(cityName, null).get("places");
        assertThat(city.toString()).isEqualTo("[{\"type\":\"CITY\",\"name\":\"" + cityName
                + "\",\"city\":\"" + cityName + "\",\"citySlug\":\"" + citySlug
                + "\",\"localitySlug\":null,\"localityUrlSlug\":null,\"listings\":3}]");
    }

    @Test
    void anAliasAndATypoFindThePlace() {
        assertThat(suggest(alias, null).get("places")).singleElement()
                .satisfies(p -> assertThat(p.get("citySlug").asString()).isEqualTo(citySlug));
        // "Kora…" with its "ra" swapped.
        assertThat(suggest("koar" + tag, null).get("places")).singleElement().satisfies(p -> {
            assertThat(p.get("localitySlug").asString()).isEqualTo(localitySlug);
            assertThat(p.get("listings").asLong()).isZero();
        });
    }

    @Test
    void completionsAreScopedByACitySlugOrAlias() {
        ListingSnapshot listing = listing(PropertyStatus.ACTIVE, null);
        publish(listing);
        awaitLive(1);

        for (String city : List.of(cityName, cityName.toLowerCase(), citySlug, alias)) {
            JsonNode suggestions = suggest("Bright 2", city).get("suggestions");
            assertThat(suggestions).as("city=%s", city).singleElement().satisfies(s -> {
                assertThat(s.get("text").asString()).isEqualTo(listing.title());
                assertThat(s.get("propertyId").asString()).isEqualTo(listing.id().toString());
                assertThat(s.get("city").asString()).isEqualTo(cityName);
            });
        }
    }

    @Test
    void anUnknownCityOnlyLosesTheScopedCompletions() {
        JsonNode body = suggest("kora" + tag, "atlantis");
        assertThat(body.get("suggestions")).isEmpty();
        assertThat(body.get("places")).singleElement()
                .satisfies(p -> assertThat(p.get("localitySlug").asString()).isEqualTo(localitySlug));
    }

    private JsonNode suggest(String q, String city) {
        return http.get().uri(b -> {
            b.path("/api/v1/search/suggest").queryParam("q", q);
            if (city != null) {
                b.queryParam("city", city);
            }
            return b.build();
        }).retrieve().body(JsonNode.class);
    }

    private void awaitLive(int listings) {
        await().atMost(TIMEOUT).pollInterval(Duration.ofSeconds(1)).untilAsserted(() -> assertThat(
                http.get().uri("/api/v1/search?city={city}", citySlug).retrieve().body(JsonNode.class)
                        .get("results").get("totalElements").asInt()).isEqualTo(listings));
    }

    private ListingSnapshot listing(PropertyStatus status, String locality) {
        UUID id = UUID.randomUUID();
        return SearchPipelineIT.withRoundTwo(SearchPipelineIT.snapshot(id, 1, status, cityName),
                id.toString().substring(0, 8), citySlug, locality, locality == null ? null : "kora" + tag,
                SellerType.OWNER, AddressVisibility.PUBLIC);
    }

    private void publish(ListingSnapshot snapshot) {
        var envelope = codec.envelope(EventTypes.LISTING_CHANGED, snapshot.id().toString(), snapshot.version(),
                snapshot);
        kafka.send(Topics.LISTING, snapshot.id().toString(), codec.write(envelope)).join();
    }
}
