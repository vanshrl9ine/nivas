package com.nivas.flow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

import com.nivas.client.ServiceTokenProvider;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.events.UserChanged;
import com.nivas.contracts.identity.Role;
import com.nivas.messaging.EventCodec;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;

/**
 * BE1-18 (F-26, UAT-217, UAT-218): the automated publish checks against a
 * stand-in for search-service's price stats.
 */
// A one-second budget here (300 ms in production) keeps a loaded build machine from timing out the answers
// that are meant to arrive; the stall below is well past it either way.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "nivas.listing.price-stats-timeout=PT1S")
@Import({ Containers.Postgres.class, Containers.Kafka.class, Containers.Redis.class,
        PublishChecksIT.ServiceToken.class })
@ActiveProfiles("test")
@RequiresDocker
class PublishChecksIT {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final String LONG_TEXT = "A bright three bedroom home on a quiet tree-lined street, with cross "
            + "ventilation in every room, a modular kitchen with a utility area, two covered balconies facing the "
            + "park, and a lift to the fourth floor. Ten minutes on foot to the metro and the weekly market.";

    /** What the stand-in answers: status and body, or a stall past the time budget. */
    static final AtomicReference<String> STATS = new AtomicReference<>();
    static final AtomicReference<Map<String, String>> LAST_QUERY = new AtomicReference<>();
    static final Set<String> SEARCH_PARAMETERS = Set.of("citySlug", "localitySlug", "listingType", "propertyType",
            "bedrooms");
    static final HttpServer SEARCH = start();

    static HttpServer start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/internal/search/price-stats", exchange -> {
                Map<String, String> query = new HashMap<>();
                for (String pair : String.valueOf(exchange.getRequestURI().getQuery()).split("&")) {
                    String[] kv = pair.split("=", 2);
                    query.put(kv[0], kv.length > 1 ? kv[1] : "");
                }
                // Exactly the parameters search-service's InternalPriceStatsController reads; anything else is
                // a contract mismatch it would silently ignore, so the stand-in refuses it.
                boolean unknown = !SEARCH_PARAMETERS.containsAll(query.keySet());
                query.put("authorization", String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
                LAST_QUERY.set(query);
                String body = unknown ? null : STATS.get();
                if ("slow".equals(body)) {
                    sleep();
                    body = "{\"count\":6,\"median\":52000,\"p10\":40000,\"p90\":70000}";
                }
                byte[] bytes = (body == null ? "{\"code\":\"down\"}" : body).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(unknown ? 400 : body == null ? 503 : 200, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
            });
            // A stalled answer keeps sleeping after the client gave up; it must not hold up the next request.
            server.setExecutor(Executors.newCachedThreadPool());
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void sleep() {
        try {
            Thread.sleep(4000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @DynamicPropertySource
    static void searchService(DynamicPropertyRegistry registry) {
        registry.add("nivas.services.search", () -> "http://127.0.0.1:" + SEARCH.getAddress().getPort());
    }

    @AfterAll
    static void stopSearch() {
        SEARCH.stop(0);
    }

    /** Stands in for the identity client credentials grant. */
    @TestConfiguration
    static class ServiceToken {
        @Bean
        ServiceTokenProvider serviceTokenProvider() {
            String token = TestTokens.service("listing-service");
            return () -> token;
        }
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    KafkaTemplate<String, String> kafka;

    @Autowired
    EventCodec codec;

    RestClient http;
    UUID koramangala;
    String admin;

    record User(UUID id, String token) {
    }

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { })
                .build();
        koramangala = jdbc.queryForObject("SELECT id FROM localities WHERE slug = 'bengaluru-koramangala'",
                UUID.class);
        admin = TestTokens.bearer(TestTokens.user(UUID.randomUUID(), Role.ADMIN));
        STATS.set("{\"count\":0,\"median\":null,\"p10\":null,\"p90\":null}");
    }

    @Test
    void contactDetailsInTheTextKeepADraftADraft() {
        User owner = user(Role.OWNER);
        for (String text : List.of("Call 98 765 43210", "+91-98765-43210",
                "nine eight seven six five four three two one zero", "Mail me at seller@example.in",
                "More photos at https://example.com/flat", "WhatsApp me for a visit")) {
            UUID id = create(owner, Map.of("description", "Sunny flat near the metro. " + text));
            var refused = status(owner, id, "PENDING_REVIEW");
            assertThat(refused.getStatusCode()).as(text).isEqualTo(HttpStatus.BAD_REQUEST);
            JsonNode error = refused.getBody().get("errors").get(0);
            assertThat(error.get("field").asString()).isEqualTo("description");
            assertThat(error.get("code").asString()).isEqualTo("contact_details_in_text");
            assertThat(error.get("message").asString())
                    .isEqualTo("Contact details can't go in the description. Seekers reach you through Nivas.");
            assertThat(statusOf(id)).as(text).isEqualTo("DRAFT");
        }
        // The title too.
        UUID titled = create(owner, Map.of("title", "2 BHK, call 9876543210"));
        assertThat(status(owner, titled, "PENDING_REVIEW").getBody().get("errors").get(0).get("field").asString())
                .isEqualTo("title");
        // And photo captions (review B1-W3-6).
        UUID captioned = create(owner, Map.of("images", List.of(Map.of("url", "https://cdn.test/1.jpg"),
                Map.of("url", "https://cdn.test/2.jpg", "caption", "Balcony. WhatsApp 98765 43210"))));
        assertThat(status(owner, captioned, "PENDING_REVIEW").getBody().get("errors").get(0).get("field")
                .asString()).isEqualTo("images[1].caption");
        // And a PUBLIC address line, which the page shows as typed (RC-WEB-CORRECTNESS-1, DEC-115 c).
        Map<String, Object> spelled = Map.of("addressLine", "Flat 2, priya{at}gmail{dot}com",
                "addressVisibility", "PUBLIC");
        var addressed = status(owner, create(owner, spelled), "PENDING_REVIEW");
        assertThat(addressed.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        JsonNode addressError = addressed.getBody().get("errors").get(0);
        assertThat(addressError.get("field").asString()).isEqualTo("addressLine");
        assertThat(addressError.get("code").asString()).isEqualTo("contact_details_in_text");
        // A PRIVATE address line is never shown, so it is not checked.
        Map<String, Object> hidden = Map.of("addressLine", "Flat 2, priya{at}gmail{dot}com",
                "addressVisibility", "PRIVATE");
        assertThat(status(owner, create(owner, hidden), "PENDING_REVIEW").getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void aLiveEditThatAddsAPhoneIsRefusedAndTheLiveVersionStands() {
        User owner = user(Role.OWNER);
        UUID id = live(owner, Map.of());
        var refused = http.put().uri("/api/v1/properties/{id}", id).header("Authorization", owner.token())
                .body(body(Map.of("description", "Call 98 765 43210 for a visit"))).retrieve()
                .toEntity(JsonNode.class);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(refused.getBody().get("errors").get(0).get("code").asString())
                .isEqualTo("contact_details_in_text");
        assertThat(jdbc.queryForObject("SELECT description FROM properties WHERE id = ?", String.class, id))
                .isEqualTo("Sunny flat, quiet street, five minutes from the station.");
        assertThat(statusOf(id)).isEqualTo("ACTIVE");
        // A draft may hold it until it is published.
        UUID draft = create(owner, Map.of());
        assertThat(http.put().uri("/api/v1/properties/{id}", draft).header("Authorization", owner.token())
                .body(body(Map.of("description", "Call 98 765 43210"))).retrieve().toBodilessEntity()
                .getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void theSameSellersCopyIsRefusedButAnotherHomeIsNot() {
        User owner = user(Role.OWNER);
        live(owner, Map.of("localityId", koramangala, "price", 40000));

        UUID copy = create(owner, Map.of("localityId", koramangala, "price", 40500));
        var refused = status(owner, copy, "PENDING_REVIEW");
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(refused.getBody().get("errors").get(0).get("code").asString()).isEqualTo("duplicate_own_listing");
        assertThat(refused.getBody().get("errors").get(0).get("message").asString())
                .isEqualTo("You already have this home live.");
        assertThat(statusOf(copy)).isEqualTo("DRAFT");

        // A different BHK, a price more than 5 % away, or another seller is fine.
        assertThat(status(owner, create(owner, Map.of("localityId", koramangala, "price", 40500, "bedrooms", 3)),
                "PENDING_REVIEW").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(status(owner, create(owner, Map.of("localityId", koramangala, "price", 43000)),
                "PENDING_REVIEW").getStatusCode()).isEqualTo(HttpStatus.OK);
        User other = user(Role.OWNER);
        assertThat(status(other, create(other, Map.of("localityId", koramangala, "price", 40000)),
                "PENDING_REVIEW").getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    /** Review B1-W3-7: plots have no bedrooms, so their size and the property type tell them apart. */
    @Test
    void plotsInOneLayoutAreNotTheSameHome() {
        User owner = user(Role.OWNER);
        Map<String, Object> plot = new HashMap<>(Map.of("localityId", koramangala, "listingType", "SALE",
                "propertyType", "PLOT", "title", "Corner plot in a gated layout", "price", 4500000,
                "carpetAreaSqft", 1200));
        plot.put("bedrooms", null);
        plot.put("bathrooms", null);
        live(owner, plot);

        Map<String, Object> nextPlot = new HashMap<>(plot);
        nextPlot.put("carpetAreaSqft", 1500);
        nextPlot.put("price", 4600000);
        assertThat(status(owner, create(owner, nextPlot), "PENDING_REVIEW").getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> shop = new HashMap<>(plot);
        shop.put("propertyType", "SHOP");
        shop.put("title", "Shop on the layout's main road");
        assertThat(status(owner, create(owner, shop), "PENDING_REVIEW").getStatusCode()).isEqualTo(HttpStatus.OK);

        var samePlot = status(owner, create(owner, plot), "PENDING_REVIEW");
        assertThat(samePlot.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(samePlot.getBody().get("errors").get(0).get("code").asString()).isEqualTo("duplicate_own_listing");
    }

    @Test
    void anotherSellersCopiedDescriptionGoesLiveAndIsFlagged() {
        User first = user(Role.OWNER);
        live(first, Map.of("description", LONG_TEXT));
        User second = user(Role.AGENT);
        UUID copy = live(second, Map.of("description", LONG_TEXT.replace("bright", "sunny")));

        assertThat(statusOf(copy)).isEqualTo("ACTIVE");
        assertThat(openFlags(copy)).containsExactly("DUPLICATE_TEXT");
        JsonNode queue = http.get().uri("/api/v1/admin/moderation/queue?type=AUTO_FLAGGED&size=100")
                .header("Authorization", admin).retrieve().body(JsonNode.class);
        assertThat(queue.get("content").valueStream().map(item -> item.get("listing").get("id").asString()))
                .contains(copy.toString());
        // Short texts are not compared; the seller's own other listings never are.
        User third = user(Role.OWNER);
        UUID shortCopy = live(third, Map.of());
        assertThat(openFlags(shortCopy)).doesNotContain("DUPLICATE_TEXT");
    }

    /** W3-QA1-BE1-2: a pasted photo link has no hash, so the link itself is compared. */
    @Test
    void aPhotoLinkFromAnotherSellersLiveListingIsFlagged() {
        String link = "https://cdn.test/" + UUID.randomUUID() + ".jpg";
        Map<String, Object> withLink = Map.of("images", List.of(Map.of("url", link)));
        User first = user(Role.OWNER);
        UUID original = live(first, withLink);
        assertThat(openFlags(original)).isEmpty();

        UUID copy = live(user(Role.AGENT), withLink);
        assertThat(statusOf(copy)).isEqualTo("ACTIVE");
        assertThat(openFlags(copy)).containsExactly("DUPLICATE_PHOTO");
        assertThat(openFlags(original)).as("the one that was there first").isEmpty();

        // An edit of a live listing is compared too.
        User third = user(Role.OWNER);
        UUID edited = live(third, Map.of());
        assertThat(openFlags(edited)).isEmpty();
        assertThat(http.put().uri("/api/v1/properties/{id}", edited).header("Authorization", third.token())
                .body(body(withLink)).retrieve().toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(openFlags(edited)).containsExactly("DUPLICATE_PHOTO");

        // Neither the seller's own photo on their next listing, nor one from a listing that is no longer live.
        for (UUID closing : List.of(copy, edited)) {
            jdbc.update("UPDATE properties SET status = 'ARCHIVED' WHERE id = ?", closing);
        }
        assertThat(status(first, original, "ARCHIVED").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(openFlags(live(first, withLink))).isEmpty();
        jdbc.update("UPDATE properties SET status = 'ARCHIVED' WHERE owner_id = ?", first.id());
        assertThat(openFlags(live(user(Role.OWNER), withLink))).isEmpty();
    }

    @Test
    void anOutlierPriceIsAWarningTheSellerConfirms() {
        STATS.set("{\"count\":6,\"median\":52000,\"p10\":40000,\"p90\":70000}");
        User owner = user(Role.OWNER);
        Map<String, Object> cheap = new HashMap<>(Map.of("localityId", koramangala, "price", 2000, "bedrooms", 3));

        var warned = http.post().uri("/api/v1/properties").header("Authorization", owner.token()).body(body(cheap))
                .retrieve().toEntity(JsonNode.class);
        assertThat(warned.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(warned.getBody().get("code").asString()).isEqualTo("publish_warning");
        assertThat(warned.getBody().get("warnings").get(0).get("code").asString()).isEqualTo("PRICE_OUTLIER");
        assertThat(warned.getBody().get("warnings").get(0).get("median").asInt()).isEqualTo(52000);
        Map<String, String> asked = LAST_QUERY.get();
        assertThat(asked).containsEntry("citySlug", "bengaluru").containsEntry("localitySlug", "bengaluru-koramangala")
                .containsEntry("listingType", "RENT").containsEntry("propertyType", "APARTMENT")
                .containsEntry("bedrooms", "3");
        assertThat(asked.get("authorization")).startsWith("Bearer ");

        cheap.put("confirmWarnings", List.of("PRICE_OUTLIER"));
        var confirmed = http.post().uri("/api/v1/properties").header("Authorization", owner.token())
                .body(body(cheap)).retrieve().toEntity(JsonNode.class);
        assertThat(confirmed.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID id = UUID.fromString(confirmed.getBody().get("id").asString());
        assertThat(openFlags(id)).containsExactly("PRICE_OUTLIER");
        // A draft is not in the queue until it is published.
        assertThat(queueIds()).doesNotContain(id.toString());
        assertThat(status(owner, id, "PENDING_REVIEW").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(status(owner, id, "ACTIVE").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(queueIds()).contains(id.toString());

        // An edit that leaves the price alone is not asked again.
        Map<String, Object> retitled = new HashMap<>(cheap);
        retitled.remove("confirmWarnings");
        retitled.put("title", "Bright 3 BHK, newly painted");
        assertThat(http.put().uri("/api/v1/properties/{id}", id).header("Authorization", owner.token())
                .body(body(retitled)).retrieve().toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.OK);
        // A price in range, or fewer than 5 comparables, is no warning.
        assertThat(createResponse(owner, Map.of("localityId", koramangala, "price", 50000, "bedrooms", 3))
                .getStatusCode()).isEqualTo(HttpStatus.CREATED);
        STATS.set("{\"count\":4,\"median\":52000,\"p10\":40000,\"p90\":70000}");
        assertThat(createResponse(owner, Map.of("localityId", koramangala, "price", 2000, "bedrooms", 3))
                .getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    @Test
    void withoutPriceStatsTheListingPublishesUnchecked() {
        User owner = user(Role.OWNER);
        Map<String, Object> cheap = Map.of("localityId", koramangala, "price", 2000, "bedrooms", 3);
        STATS.set(null);
        assertThat(createResponse(owner, cheap).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        STATS.set("slow");
        long started = System.nanoTime();
        assertThat(createResponse(owner, cheap).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(3500));
    }

    // -- helpers -------------------------------------------------------------

    User user(Role role) {
        UUID id = UUID.randomUUID();
        var envelope = codec.envelope(EventTypes.USER_UPDATED, id.toString(), 1,
                new UserChanged(id, id + "@example.test", "Asha Rao", "+919812345678", true, role, true));
        kafka.send(Topics.USER, id.toString(), codec.write(envelope)).join();
        await().atMost(TIMEOUT).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM seller_profiles WHERE user_id = ?", Long.class, id) == 1);
        return new User(id, TestTokens.bearer(TestTokens.user(id, role)));
    }

    Map<String, Object> body(Map<String, Object> overrides) {
        Map<String, Object> body = new HashMap<>(Map.ofEntries(
                Map.entry("title", "Bright 2 BHK near the metro"),
                Map.entry("description", "Sunny flat, quiet street, five minutes from the station."),
                Map.entry("listingType", "RENT"), Map.entry("propertyType", "APARTMENT"),
                Map.entry("price", 40000), Map.entry("bedrooms", 2), Map.entry("bathrooms", 2),
                Map.entry("carpetAreaSqft", 900), Map.entry("city", "Bengaluru"), Map.entry("state", "Karnataka"),
                Map.entry("latitude", 12.97), Map.entry("longitude", 77.59),
                // Each listing its own photo: the same link on two sellers' listings is a flagged copy.
                Map.entry("images", List.of(Map.of("url", "https://cdn.test/" + UUID.randomUUID() + ".jpg")))));
        body.putAll(overrides);
        return body;
    }

    ResponseEntity<JsonNode> createResponse(User owner, Map<String, Object> overrides) {
        return http.post().uri("/api/v1/properties").header("Authorization", owner.token()).body(body(overrides))
                .retrieve().toEntity(JsonNode.class);
    }

    UUID create(User owner, Map<String, Object> overrides) {
        var created = createResponse(owner, overrides);
        assertThat(created.getStatusCode()).as("create: %s", created.getBody()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString(created.getBody().get("id").asString());
    }

    UUID live(User owner, Map<String, Object> overrides) {
        UUID id = create(owner, overrides);
        for (String status : List.of("PENDING_REVIEW", "ACTIVE")) {
            var response = status(owner, id, status);
            assertThat(response.getStatusCode()).as("%s: %s", status, response.getBody()).isEqualTo(HttpStatus.OK);
        }
        return id;
    }

    ResponseEntity<JsonNode> status(User owner, UUID id, String status) {
        return http.patch().uri("/api/v1/properties/{id}/status", id).header("Authorization", owner.token())
                .body(Map.of("status", status)).retrieve().toEntity(JsonNode.class);
    }

    String statusOf(UUID id) {
        return jdbc.queryForObject("SELECT status FROM properties WHERE id = ?", String.class, id);
    }

    List<String> openFlags(UUID id) {
        return jdbc.queryForList("SELECT code FROM listing_flags WHERE property_id = ? AND resolved_at IS NULL "
                + "AND code <> 'NEW_SELLER' ORDER BY code", String.class, id);
    }

    List<String> queueIds() {
        JsonNode queue = http.get().uri("/api/v1/admin/moderation/queue?type=AUTO_FLAGGED&size=100")
                .header("Authorization", admin).retrieve().body(JsonNode.class);
        return queue.get("content").valueStream().map(item -> item.get("listing").get("id").asString()).toList();
    }
}
