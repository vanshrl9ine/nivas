package com.nivas.home;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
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
 * The trending threshold on the city home page (BE2-25, F-23, T-18; UAT-210
 * API), with the defaults: 20 views over seven days, 4 listings.
 *
 * <p>Listings go through the real pipeline; views are written straight into
 * the daily Redis sets the {@code ListingViewed} consumer keeps, on the days
 * the test needs. Same application context as {@code StatsIT}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = { "nivas.rate-limit.search.permits=100000",
                "nivas.search.sitemap-bucket-page-size=2" })
@Import({ Containers.Elasticsearch.class, Containers.Kafka.class, Containers.Redis.class })
@ActiveProfiles("test")
@RequiresDocker
class TrendingThresholdIT {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    @MockitoBean
    PlacementClient placements;

    @Autowired
    KafkaTemplate<String, String> kafka;

    @Autowired
    EventCodec codec;

    @Autowired
    PlacesClient places;

    @Autowired
    StringRedisTemplate redis;

    @LocalServerPort
    int port;

    RestClient http;
    String city;
    String name;
    LocalDate today;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> { })
                .build();
        when(placements.live(anyString(), any())).thenAnswer(call -> new LivePlacements(call.getArgument(0),
                call.getArgument(1), List.of(), false));
        when(placements.liveWithin(anyString(), any())).thenAnswer(call -> new LivePlacements(call.getArgument(0),
                call.getArgument(1), List.of(), List.of(), false));

        int n = ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999);
        city = "trendville" + n;
        name = "Trendville " + n;
        today = LocalDate.now(ZoneOffset.UTC);
        PlacesClient.Directory current = places.cached().orElse(null);
        List<PlacesClient.City> cities = new ArrayList<>(current == null ? List.of() : current.cities());
        cities.add(new PlacesClient.City(city, name, "Karnataka", true));
        places.replace(new PlacesClient.Directory(current == null ? 1 : current.version() + 1, cities,
                current == null ? List.of() : current.localities(),
                current == null ? List.of() : current.aliases()));
    }

    @Test
    void trendingNeedsFourListingsWithTwentyViewsThisWeekAndRecentTakesItsPlaceUntilThen() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        UUID third = UUID.randomUUID();
        UUID fourth = UUID.randomUUID();
        UUID closed = UUID.randomUUID();
        UUID elsewhere = UUID.randomUUID();
        publish(first, city, PropertyStatus.ACTIVE);
        publish(second, city, PropertyStatus.ACTIVE);
        publish(third, city, PropertyStatus.ACTIVE);
        publish(fourth, city, PropertyStatus.ACTIVE);
        publish(closed, city, PropertyStatus.RENTED);
        publish(elsewhere, "otherville-" + city, PropertyStatus.ACTIVE);
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(http.get()
                .uri(b -> b.path("/api/v1/search").queryParam("city", city).build())
                .retrieve().body(JsonNode.class).path("results").path("totalElements").asLong()).isEqualTo(4));

        views(third, 2, 30);              // all two days ago
        views(first, 0, 26);
        views(second, 0, 10);
        views(second, 3, 15);             // 25 over the week
        views(fourth, 0, 19);             // one short today...
        views(fourth, 8, 40);             // ...and these are outside the window
        views(closed, 0, 100);            // not live: never trending
        views(elsewhere, 0, 100);         // another city's

        // Three qualify: no trending, recent instead.
        JsonNode below = home();
        assertThat(ids(below)).containsExactly("recent");
        assertThat(listings(below, "recent")).hasSize(4);

        // The fourth reaches 20: trending, most viewed first, and no recent.
        views(fourth, 0, 1);
        JsonNode above = home();
        assertThat(ids(above)).containsExactly("trending");
        assertThat(section(above, "trending").path("title").asString()).isEqualTo("Trending in " + name);
        assertThat(listings(above, "trending")).containsExactly(third.toString(), first.toString(),
                second.toString(), fourth.toString());
    }

    // -- helpers -----------------------------------------------------------------------

    /** {@code count} views of a listing, {@code daysAgo} days ago (UTC), in the consumer's daily set. */
    private void views(UUID listing, int daysAgo, int count) {
        String key = "search:trending:" + today.minusDays(daysAgo);
        redis.opsForZSet().incrementScore(key, listing.toString(), count);
        redis.expire(key, Duration.ofDays(8));
    }

    private JsonNode home() {
        // The week's sum is cached for a minute; the test wants it now.
        redis.delete("search:trending-7d:" + today);
        var response = http.get().uri("/api/v1/home/{city}", city).retrieve().toEntity(JsonNode.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        return response.getBody();
    }

    private static List<String> ids(JsonNode page) {
        return page.path("sections").valueStream().map(s -> s.path("id").asString()).toList();
    }

    private static JsonNode section(JsonNode page, String id) {
        return page.path("sections").valueStream().filter(s -> id.equals(s.path("id").asString())).findFirst()
                .orElseThrow();
    }

    private static List<String> listings(JsonNode page, String id) {
        return section(page, id).path("listings").valueStream().map(l -> l.path("id").asString()).toList();
    }

    private void publish(UUID id, String citySlug, PropertyStatus status) {
        Instant now = Instant.now();
        String locality = citySlug + "-centre";
        ListingSnapshot snapshot = new ListingSnapshot(id, 1L, UUID.randomUUID(), status, "A home in " + citySlug,
                "Quiet and bright.", ListingType.RENT, PropertyType.APARTMENT, PossessionStatus.READY_TO_MOVE,
                null, null, Furnishing.SEMI_FURNISHED, List.of(), (short) 2, (short) 2, (short) 1, (short) 3,
                (short) 10, (short) 5, 900, 1100, BigDecimal.valueOf(30_000), null, BigDecimal.ZERO, null, null,
                false, UUID.nameUUIDFromBytes(locality.getBytes()), locality, "centre",
                citySlug.equals(city) ? name : citySlug, "Karnataka", "560034", null, 12.93, 77.62, null, false, 0L,
                3, "https://img.example/1.jpg", 70, null, status == PropertyStatus.ACTIVE ? now : null,
                now.plus(Duration.ofDays(60)), now, now, "t7e7" + id.toString().substring(0, 4), null, citySlug,
                "centre", SellerType.OWNER, null, null, false);
        kafka.send(Topics.LISTING, id.toString(), codec.write(codec.envelope(EventTypes.LISTING_CHANGED,
                id.toString(), snapshot.version(), snapshot))).join();
    }
}
