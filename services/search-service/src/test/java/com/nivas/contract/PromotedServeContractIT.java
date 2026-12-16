package com.nivas.contract;

import static com.nivas.contract.SearchContractIT.JSON;
import static com.nivas.contract.SearchContractIT.assertProblem;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.web.client.RestClient;

import com.nivas.contract.SearchContractIT.Listing;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.identity.Role;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.messaging.EventCodec;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;

/**
 * Launch contract for serving promoted placements (backlog §3.10, BE2-15 with BE2-14's internal read; QA1-E).
 *
 * <p>Monetization is an in-process HTTP stand-in answering {@code /internal/placements/live} (and the token
 * endpoint), shared with {@link SearchContractIT} through one application context, so the rule under test is search's own: ACTIVE only, the page's filters applied (PL-2/PL-3),
 * request validation, and failing open when monetization is slow.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "nivas.rate-limit.search.permits=100000")
@Import({ Containers.Elasticsearch.class, Containers.Kafka.class, Containers.Redis.class })
@ActiveProfiles("test")
@RequiresDocker
@ExtendWith(SearchContractIT.Pending.class)
@ContextConfiguration(initializers = PromotedServeContractIT.StandIns.class)
class PromotedServeContractIT {

    static final Monetization MONETIZATION = Monetization.start();

    /**
     * Points search at the monetization stand-in. {@link SearchContractIT} uses the same initializer, so both
     * classes share one application context and one Elasticsearch container: a context per class kept three
     * Elasticsearch containers alive in one JVM (with SearchPipelineIT's), more than a loaded build host starts in
     * time.
     */
    static final class StandIns implements ApplicationContextInitializer<ConfigurableApplicationContext> {
        @Override
        public void initialize(ConfigurableApplicationContext context) {
            TestPropertyValues.of("nivas.services.monetization=" + MONETIZATION.url(),
                    // listing-service's places directory and resolver (review Q1-W1-1): the same stand-in, read on
                    // every call so a test's own city is known as soon as the test registers it.
                    "nivas.services.listing=" + MONETIZATION.url(), "nivas.search.places-refresh=PT0S",
                    "nivas.client.token-uri=" + MONETIZATION.url() + "/oauth2/token").applyTo(context);
        }
    }


    @LocalServerPort
    int port;

    @Autowired
    KafkaTemplate<String, String> kafka;

    @Autowired
    EventCodec codec;

    RestClient http;
    String city;
    String citySlug;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { })
                .build();
        long n = Math.abs(UUID.randomUUID().getLeastSignificantBits() % 1_000_000);
        citySlug = "promoville" + n;
        city = "Promoville" + n;
        MONETIZATION.city(citySlug, city);
    }

    /** UAT-139, UAT-140 (PL-1/2/3): only ACTIVE listings that match the page's own filters are served. */
    @Test
    void servesOnlyActiveListingsMatchingThePage() {
        UUID match = UUID.randomUUID();
        UUID threeBhk = UUID.randomUUID();
        UUID archived = UUID.randomUUID();
        UUID organic = UUID.randomUUID();
        publish(Listing.of(match, city, citySlug).build());
        publish(Listing.of(threeBhk, city, citySlug).bedrooms(3).build());
        publish(Listing.of(archived, city, citySlug).status(PropertyStatus.ARCHIVED).build());
        publish(Listing.of(organic, city, citySlug).build());
        MONETIZATION.live("SEARCH_TOP", citySlug, match, threeBhk, archived);
        awaitIndexed(3);

        String query = "/api/v1/search/promoted?surfaces=SEARCH_TOP&listingType=RENT&city=" + citySlug + "&bedrooms=2";
        ResponseEntity<String> r = get(query, null);
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(200);
        JsonNode body = JSON.readTree(r.getBody());
        assertThat(body.get("context").get("citySlug").asString()).isEqualTo(citySlug);
        assertThat(body.get("top")).hasSize(1);
        JsonNode item = body.get("top").get(0);
        assertThat(item.get("surface").asString()).isEqualTo("SEARCH_TOP");
        assertThat(item.get("position").asInt()).isEqualTo(1);
        assertThat(item.get("creativeSlot").asString()).isEqualTo("search_top_1");
        assertThat(item.get("placementId").asString()).isEqualTo(MONETIZATION.placementId(match));
        assertThat(item.get("impressionToken").asString()).startsWith("v1.");
        assertThat(item.get("listing").get("id").asString()).isEqualTo(match.toString());
        assertThat(item.get("listing").get("ref").asString()).isEqualTo(Listing.ref(match));
        assertThat(body.get("sidebar")).isEmpty();
        assertThat(r.getHeaders().getCacheControl()).contains("public", "max-age=60");

        // Never personalised: a bearer token changes nothing.
        String bearer = TestTokens.bearer(TestTokens.user(UUID.randomUUID(), Role.SEEKER));
        JsonNode signedIn = JSON.readTree(get(query, bearer).getBody());
        assertThat(signedIn.get("top").get(0).get("listing").get("id").asString()).isEqualTo(match.toString());
    }

    /** UAT-141: a surface whose own requirement is missing is silently empty (SEARCH_TOP needs a listing type). */
    @Test
    void missingSurfaceRequirementIsEmptyNotAnError() {
        UUID match = UUID.randomUUID();
        publish(Listing.of(match, city, citySlug).build());
        MONETIZATION.live("SEARCH_TOP", citySlug, match);
        awaitIndexed(1);
        ResponseEntity<String> r = get("/api/v1/search/promoted?surfaces=SEARCH_TOP&city=" + citySlug, null);
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(200);
        assertThat(JSON.readTree(r.getBody()).get("top")).isEmpty();
    }

    /** §3.10: requests that can never be served are rejected with invalid_parameter. */
    @Test
    void unservableRequestsAreRejected() {
        String base = "/api/v1/search/promoted?listingType=RENT&city=" + citySlug;
        assertProblem(get(base, null), 400, "invalid_parameter");
        assertProblem(get(base + "&surfaces=ALERT_EMAIL", null), 400, "invalid_parameter");
        assertProblem(get(base + "&surfaces=CITY_HOME_HERO", null), 400, "invalid_parameter");
        assertProblem(get(base + "&surfaces=NOT_A_SURFACE", null), 400, "invalid_parameter");
        assertProblem(get(base + "&surfaces=SIMILAR_RAIL", null), 400, "invalid_parameter");
        assertProblem(get(base + "&surfaces=SIMILAR_RAIL,SEARCH_TOP&forListing=" + UUID.randomUUID(), null),
                400, "invalid_parameter");
        assertProblem(get("/api/v1/search/promoted?surfaces=SEARCH_TOP&listingType=RENT", null), 400,
                "invalid_parameter");
        assertProblem(get(base + "&surfaces=SEARCH_TOP&minPrice=9&maxPrice=1", null), 400, "invalid_parameter");
    }

    /** UAT-143: the similar rail skips the viewed listing and its owner's other listings, and honours opt-out. */
    @Test
    void similarRailExcludesTheViewedListingAndItsOwner() {
        UUID seller = UUID.randomUUID();
        UUID viewed = UUID.randomUUID();
        UUID sameOwner = UUID.randomUUID();
        UUID rival = UUID.randomUUID();
        UUID optedOut = UUID.randomUUID();
        publish(Listing.of(viewed, city, citySlug).owner(seller).build());
        publish(Listing.of(sameOwner, city, citySlug).owner(seller).build());
        publish(Listing.of(rival, city, citySlug).price(45000).build());
        publish(Listing.of(optedOut, city, citySlug).owner(UUID.randomUUID()).conquestOptOut().build());
        MONETIZATION.live("SIMILAR_RAIL", citySlug, viewed, sameOwner, rival);
        awaitIndexed(4);

        JsonNode rail = JSON.readTree(get("/api/v1/search/promoted?surfaces=SIMILAR_RAIL&forListing=" + viewed, null)
                .getBody()).get("rail");
        assertThat(rail).hasSize(1);
        assertThat(rail.get(0).get("listing").get("id").asString()).isEqualTo(rival.toString());
        assertThat(rail.get(0).get("creativeSlot").asString()).isEqualTo("similar_rail_1");

        JsonNode none = JSON.readTree(get("/api/v1/search/promoted?surfaces=SIMILAR_RAIL&forListing=" + optedOut,
                null).getBody()).get("rail");
        assertThat(none).as("conquest opt-out").isEmpty();
    }

    /** UAT-146: monetization slower than 300 ms never breaks the page: empty arrays, short cache. */
    @Test
    void failsOpenWhenMonetizationIsSlow() {
        UUID match = UUID.randomUUID();
        publish(Listing.of(match, city, citySlug).build());
        MONETIZATION.live("SEARCH_TOP", citySlug, match);
        MONETIZATION.slowScopes.add(citySlug);
        awaitIndexed(1);
        long started = System.nanoTime();
        ResponseEntity<String> r = get(
                "/api/v1/search/promoted?surfaces=SEARCH_TOP&listingType=RENT&city=" + citySlug, null);
        long tookMs = (System.nanoTime() - started) / 1_000_000;
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(200);
        JsonNode body = JSON.readTree(r.getBody());
        assertThat(body.get("top")).isEmpty();
        assertThat(body.get("sidebar")).isEmpty();
        assertThat(r.getHeaders().getCacheControl()).contains("max-age=10");
        assertThat(tookMs).as("answered without waiting for monetization").isLessThan(1500);
    }

    // ------------------------------------------------------------------------------------------ helpers

    private ResponseEntity<String> get(String path, String bearer) {
        var spec = http.get().uri(path);
        if (bearer != null) {
            spec.header("Authorization", bearer);
        }
        return spec.retrieve().toEntity(String.class);
    }

    private void publish(ListingSnapshot s) {
        var envelope = codec.envelope(EventTypes.LISTING_CHANGED, s.id().toString(), s.version(), s);
        kafka.send(Topics.LISTING, s.id().toString(), codec.write(envelope)).join();
    }

    private void awaitIndexed(int active) {
        await().atMost(Duration.ofSeconds(30)).until(() -> {
            ResponseEntity<String> r = get("/api/v1/search?city=" + citySlug, null);
            return r.getStatusCode().value() == 200
                    && JSON.readTree(r.getBody()).get("results").get("content").size() == active;
        });
    }

    /**
     * Monetization stand-in: live placements per (surface, scope), optional slowness, a service token. It also
     * answers listing-service's places directory ({@code GET /internal/places}, §3.1) with the cities the tests
     * registered, and its public resolver with 404 for anything else.
     */
    static final class Monetization {
        final HttpServer server;
        final Map<String, String> cities = new ConcurrentHashMap<>();
        final Map<String, List<UUID>> live = new ConcurrentHashMap<>();
        final Map<UUID, String> placementIds = new ConcurrentHashMap<>();
        final java.util.Set<String> slowScopes = ConcurrentHashMap.newKeySet();

        private Monetization(HttpServer server) {
            this.server = server;
        }

        static Monetization start() {
            try {
                HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                s.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
                Monetization m = new Monetization(s);
                s.createContext("/", m::handle);
                s.start();
                return m;
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        void live(String surface, String scope, UUID... listings) {
            live.put(surface + "|" + scope, List.of(listings));
            for (UUID l : listings) {
                placementIds.computeIfAbsent(l, x -> UUID.randomUUID().toString());
            }
        }

        /** Makes a test's city an active city of the directory (with its Koramangala locality). */
        void city(String slug, String name) {
            cities.put(slug, name);
        }

        String placementId(UUID listing) {
            return placementIds.get(listing);
        }

        private void handle(HttpExchange ex) throws IOException {
            String path = ex.getRequestURI().getPath();
            String json;
            if (path.equals("/oauth2/token")) {
                json = "{\"access_token\":\"" + TestTokens.service("search-service")
                        + "\",\"token_type\":\"Bearer\",\"expires_in\":3600}";
            } else if (path.equals("/internal/places")) {
                List<String> city = new ArrayList<>();
                List<String> localities = new ArrayList<>();
                cities.forEach((slug, name) -> {
                    city.add("{\"slug\":\"" + slug + "\",\"name\":\"" + name + "\",\"state\":\"Karnataka\","
                            + "\"active\":true}");
                    localities.add("{\"slug\":\"" + slug + "-koramangala\",\"urlSlug\":\"koramangala\","
                            + "\"name\":\"Koramangala\",\"citySlug\":\"" + slug + "\",\"latitude\":12.9352,"
                            + "\"longitude\":77.6245}");
                });
                json = "{\"version\":" + cities.size() + ",\"cities\":[" + String.join(",", city)
                        + "],\"localities\":[" + String.join(",", localities) + "]}";
            } else if (path.equals("/internal/placements/live")) {
                Map<String, String> q = new java.util.HashMap<>();
                String raw = ex.getRequestURI().getQuery();
                for (String kv : raw == null ? new String[0] : raw.split("&")) {
                    String[] p = kv.split("=", 2);
                    q.put(p[0], p.length > 1 ? java.net.URLDecoder.decode(p[1], StandardCharsets.UTF_8) : "");
                }
                String surface = q.getOrDefault("surface", "");
                String scope = q.getOrDefault("scope", "");
                if (slowScopes.contains(scope)) {
                    try {
                        Thread.sleep(2000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                List<UUID> ids = live.getOrDefault(surface + "|" + scope, List.of());
                List<String> placements = new ArrayList<>();
                for (int i = 0; i < ids.size(); i++) {
                    placements.add("{\"placementId\":\"" + placementIds.get(ids.get(i)) + "\",\"listingId\":\""
                            + ids.get(i) + "\",\"slotIndex\":" + (i + 1) + ",\"endsOn\":\""
                            + LocalDate.now().plusDays(20) + "\"}");
                }
                json = "{\"surface\":\"" + surface + "\",\"scope\":\"" + scope + "\",\"listingIds\":["
                        + String.join(",", ids.stream().map(id -> "\"" + id + "\"").toList())
                        + "],\"placements\":[" + String.join(",", placements) + "],\"takenOver\":false}";
            } else {
                ex.sendResponseHeaders(404, -1);
                ex.close();
                return;
            }
            byte[] out = json.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        }
    }
}
