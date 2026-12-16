package com.nivas.map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;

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
import org.springframework.web.util.UriBuilder;

import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.listing.AddressVisibility;
import com.nivas.contracts.listing.Furnishing;
import com.nivas.contracts.listing.ListingType;
import com.nivas.contracts.listing.PossessionStatus;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.contracts.listing.PropertyType;
import com.nivas.contracts.listing.SellerType;
import com.nivas.messaging.EventCodec;
import com.nivas.placement.PlacementClient;
import com.nivas.placement.PlacementClient.LivePlacements;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;

import tools.jackson.databind.JsonNode;

/**
 * Map search (BE2-27, F-37, §3.12; UAT-240 API): clusters when the box holds
 * more than 200 listings or the map is below zoom 13, else pins at the public
 * projection; a drawn polygon on {@code /search} and {@code /search/map}.
 * Every query names the test's own city, so other tests' listings never count.
 * Same application context as {@code StatsIT}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = { "nivas.rate-limit.search.permits=100000",
                "nivas.search.sitemap-bucket-page-size=2" })
@Import({ Containers.Elasticsearch.class, Containers.Kafka.class, Containers.Redis.class })
@ActiveProfiles("test")
@RequiresDocker
class MapIT {

    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    /** minLon,minLat,maxLon,maxLat around every fixture point. */
    private static final String BOX = "77.50,12.80,77.80,13.10";

    @MockitoBean
    PlacementClient placements;

    @Autowired
    KafkaTemplate<String, String> kafka;

    @Autowired
    EventCodec codec;

    @LocalServerPort
    int port;

    RestClient http;
    String city;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> { })
                .build();
        when(placements.live(anyString(), any())).thenAnswer(call -> new LivePlacements(call.getArgument(0),
                call.getArgument(1), List.of(), false));
        when(placements.liveWithin(anyString(), any())).thenAnswer(call -> new LivePlacements(call.getArgument(0),
                call.getArgument(1), List.of(), List.of(), false));
        city = "mapville" + ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999);
    }

    @Test
    void zoomedInOnAFewListingsGivesPinsAtThePublicProjection() {
        List<UUID> ids = index(List.of(
                home(12.934567, 77.612345, "PUBLIC", ListingType.RENT),
                home(12.935678, 77.613456, "PRIVATE", ListingType.RENT),
                home(12.936789, 77.614567, "PRIVATE", ListingType.SALE),
                home(12.97, 77.64, "PUBLIC", ListingType.SALE)));

        ResponseEntity<JsonNode> response = map(q -> q.queryParam("bbox", BOX).queryParam("zoom", 14));
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("public, max-age=60");
        JsonNode body = response.getBody();
        assertThat(body.path("total").asLong()).isEqualTo(4);
        assertThat(body.has("clusters")).isFalse();
        assertThat(body.path("pins").size()).isEqualTo(4);
        for (JsonNode pin : body.path("pins")) {
            assertThat(pin.propertyNames()).containsExactlyInAnyOrder("id", "ref", "slug", "lat", "lon", "price",
                    "bedrooms", "listingType");
            assertThat(ids).contains(UUID.fromString(pin.path("id").asString()));
        }
        JsonNode publicPin = pin(body, ids.get(0));
        assertThat(publicPin.path("lat").asDouble()).isEqualTo(12.935);
        assertThat(publicPin.path("lon").asDouble()).isEqualTo(77.612);
        // A private address is never finer than 2 decimal places, whatever the index holds.
        JsonNode privatePin = pin(body, ids.get(1));
        assertThat(privatePin.path("lat").asDouble()).isEqualTo(12.94);
        assertThat(privatePin.path("lon").asDouble()).isEqualTo(77.61);

        // The search filters apply.
        JsonNode sales = map(q -> q.queryParam("bbox", BOX).queryParam("zoom", 14)
                .queryParam("listingType", "SALE")).getBody();
        assertThat(sales.path("total").asLong()).isEqualTo(2);
        // A box elsewhere holds none of them.
        assertThat(map(q -> q.queryParam("bbox", "72.80,18.90,72.90,19.00").queryParam("zoom", 14)).getBody()
                .path("total").asLong()).isZero();
    }

    @Test
    void zoomedOutGivesClustersAndAClusterWithAPrivateHomeIsCoarse() {
        index(List.of(
                home(12.934567, 77.612345, "PRIVATE", ListingType.RENT),
                home(13.051234, 77.751234, "PUBLIC", ListingType.RENT),
                home(13.052345, 77.752345, "PUBLIC", ListingType.RENT)));

        JsonNode body = map(q -> q.queryParam("bbox", BOX).queryParam("zoom", 10)).getBody();
        assertThat(body.path("total").asLong()).isEqualTo(3);
        assertThat(body.has("pins")).isFalse();
        long counted = 0;
        for (JsonNode cluster : body.path("clusters")) {
            counted += cluster.path("count").asLong();
            assertThat(cluster.propertyNames()).containsExactlyInAnyOrder("lat", "lon", "count");
        }
        assertThat(counted).isEqualTo(3);
        // The private home is alone in its cell: its centre is at 2 decimal places.
        JsonNode alone = body.path("clusters").valueStream()
                .filter(c -> c.path("lat").asDouble() < 13).findFirst().orElseThrow();
        assertThat(alone.path("count").asLong()).isEqualTo(1);
        assertThat(alone.path("lat").asDouble()).isEqualTo(12.93);
        assertThat(alone.path("lon").asDouble()).isEqualTo(77.61);
        JsonNode pair = body.path("clusters").valueStream()
                .filter(c -> c.path("lat").asDouble() > 13).findFirst().orElseThrow();
        assertThat(pair.path("count").asLong()).isEqualTo(2);
        assertThat(BigDecimal.valueOf(pair.path("lat").asDouble()).scale()).isLessThanOrEqualTo(3);
    }

    @Test
    void moreThanTwoHundredListingsAreClusteredEvenZoomedIn() {
        List<Home> many = new ArrayList<>();
        for (int i = 0; i < 201; i++) {
            many.add(home(12.90 + (i % 20) * 0.001, 77.60 + (i / 20) * 0.001, "PUBLIC", ListingType.RENT));
        }
        index(many);

        JsonNode body = map(q -> q.queryParam("bbox", BOX).queryParam("zoom", 16)).getBody();
        assertThat(body.path("total").asLong()).isEqualTo(201);
        assertThat(body.has("pins")).isFalse();
        assertThat(body.path("clusters").valueStream().mapToLong(c -> c.path("count").asLong()).sum())
                .isEqualTo(201);
    }

    @Test
    void aPolygonNarrowsSearchAndMapAndMoreThanTwentyVerticesAreRefused() {
        List<UUID> ids = index(List.of(
                home(12.934, 77.612, "PUBLIC", ListingType.RENT),
                home(12.936, 77.614, "PUBLIC", ListingType.RENT),
                home(13.050, 77.750, "PUBLIC", ListingType.RENT)));
        // A triangle around the first two only.
        String triangle = "12.92,77.60;12.95,77.60;12.95,77.63";

        JsonNode search = http.get().uri(b -> b.path("/api/v1/search").queryParam("city", city)
                .queryParam("polygon", triangle).build()).retrieve().body(JsonNode.class);
        assertThat(search.path("results").path("totalElements").asLong()).isEqualTo(2);
        assertThat(search.path("results").path("content").valueStream().map(r -> r.path("id").asString()))
                .containsExactlyInAnyOrder(ids.get(0).toString(), ids.get(1).toString());

        JsonNode inMap = map(q -> q.queryParam("bbox", BOX).queryParam("zoom", 14)
                .queryParam("polygon", triangle)).getBody();
        assertThat(inMap.path("total").asLong()).isEqualTo(2);

        StringBuilder tooMany = new StringBuilder();
        for (int i = 0; i < 21; i++) {
            double angle = 2 * Math.PI * i / 21;
            tooMany.append(i == 0 ? "" : ";").append(12.95 + 0.05 * Math.sin(angle)).append(',')
                    .append(77.65 + 0.05 * Math.cos(angle));
        }
        for (String bad : List.of(tooMany.toString(), "12.9,77.6;12.95", "12.9,77.6;12.9,77.6;12.9,77.6",
                "a,b;c,d;e,f", "95,77.6;12.9,77.7;12.8,77.6")) {
            ResponseEntity<JsonNode> refused = http.get().uri(b -> b.path("/api/v1/search")
                    .queryParam("polygon", bad).build()).retrieve().toEntity(JsonNode.class);
            assertThat(refused.getStatusCode().value()).as(bad).isEqualTo(400);
            assertThat(refused.getBody().path("code").asString()).as(bad).isEqualTo("invalid_parameter");
            assertThat(map(q -> q.queryParam("bbox", BOX).queryParam("zoom", 14).queryParam("polygon", bad))
                    .getStatusCode().value()).as(bad).isEqualTo(400);
        }
        // The ring may be sent closed: 20 vertices plus the first again is fine.
        StringBuilder twenty = new StringBuilder();
        for (int i = 0; i <= 20; i++) {
            double angle = 2 * Math.PI * (i % 20) / 20;
            twenty.append(i == 0 ? "" : ";").append(12.95 + 0.05 * Math.sin(angle)).append(',')
                    .append(77.65 + 0.05 * Math.cos(angle));
        }
        assertThat(map(q -> q.queryParam("bbox", BOX).queryParam("zoom", 14).queryParam("polygon",
                twenty.toString())).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void aBoxAndAZoomAreRequired() {
        ResponseEntity<JsonNode> noBox = map(q -> q.queryParam("zoom", 14));
        assertThat(noBox.getStatusCode().value()).isEqualTo(400);
        assertThat(noBox.getBody().path("code").asString()).isEqualTo("invalid_parameter");
        assertThat(map(q -> q.queryParam("bbox", BOX)).getBody().path("code").asString())
                .isEqualTo("invalid_parameter");
        assertThat(map(q -> q.queryParam("bbox", "77.5,13.1,77.8,12.8").queryParam("zoom", 14))
                .getStatusCode().value()).isEqualTo(400);
        assertThat(map(q -> q.queryParam("bbox", BOX).queryParam("zoom", 30)).getStatusCode().value())
                .isEqualTo(400);
    }

    // -- helpers -----------------------------------------------------------------------

    private ResponseEntity<JsonNode> map(Consumer<UriBuilder> query) {
        return http.get().uri(b -> {
            b.path("/api/v1/search/map").queryParam("city", city);
            query.accept(b);
            return b.build();
        }).retrieve().toEntity(JsonNode.class);
    }

    private static JsonNode pin(JsonNode body, UUID id) {
        return body.path("pins").valueStream().filter(p -> id.toString().equals(p.path("id").asString()))
                .findFirst().orElseThrow();
    }

    record Home(UUID id, double lat, double lon, String visibility, ListingType type) {
    }

    private static Home home(double lat, double lon, String visibility, ListingType type) {
        return new Home(UUID.randomUUID(), lat, lon, visibility, type);
    }

    private List<UUID> index(List<Home> homes) {
        Instant now = Instant.now();
        for (Home h : homes) {
            String locality = city + "-centre";
            ListingSnapshot snapshot = new ListingSnapshot(h.id(), 1L, UUID.randomUUID(), PropertyStatus.ACTIVE,
                    "A home in " + city, "Quiet and bright.", h.type(), PropertyType.APARTMENT,
                    PossessionStatus.READY_TO_MOVE, null, null, Furnishing.SEMI_FURNISHED, List.of(), (short) 2,
                    (short) 2, (short) 1, (short) 3, (short) 10, (short) 5, 900, 1100,
                    BigDecimal.valueOf(h.type() == ListingType.RENT ? 30_000 : 9_000_000), null, BigDecimal.ZERO,
                    null, null, false, UUID.nameUUIDFromBytes(locality.getBytes()), locality, "centre",
                    "Mapville", "Karnataka", "560034", null, h.lat(), h.lon(), null, false, 0L, 3,
                    "https://img.example/1.jpg", 70, null, now, now.plus(Duration.ofDays(60)), now, now,
                    "m4p" + h.id().toString().substring(0, 5), null, city, "centre", SellerType.OWNER,
                    AddressVisibility.valueOf(h.visibility()), null, false);
            kafka.send(Topics.LISTING, h.id().toString(), codec.write(codec.envelope(EventTypes.LISTING_CHANGED,
                    h.id().toString(), snapshot.version(), snapshot))).join();
        }
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(http.get()
                .uri(b -> b.path("/api/v1/search").queryParam("city", city).queryParam("size", 1).build())
                .retrieve().body(JsonNode.class).path("results").path("totalElements").asLong())
                .isEqualTo(homes.size()));
        return homes.stream().map(Home::id).toList();
    }
}
