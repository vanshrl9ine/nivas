package com.nivas.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

import com.nivas.contracts.identity.Role;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The server-side GA4 {@code listing_published} (BE1-20, F-36, UAT-235)
 * against a stand-in for GA's {@code /mp/collect}: one request per listing, on
 * its first publish, with the listing id and no personal data; none without a
 * consented client id; at most three attempts; the API secret never in the
 * logs. The switched-off default is checked in
 * {@code MeasurementProtocolSenderTest}.
 */
@RequiresDocker
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "nivas.analytics.ga-mp.enabled=true",
        "nivas.analytics.ga-mp.measurement-id=G-TEST0002",
        "nivas.analytics.ga-mp.api-secret=" + ListingPublishedMeasurementIT.SECRET,
        "nivas.analytics.ga-mp.poll-interval=PT0.2S" })
@ActiveProfiles("test")
@Import({ Containers.Postgres.class, Containers.Kafka.class, Containers.Redis.class })
class ListingPublishedMeasurementIT {

    static final String SECRET = "mp-listing-secret-never-logged-8c1d";
    private static final String CLIENT_ID = "987654321.1765000123";
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Every event GA's stand-in accepted: its query string and body. */
    private static final List<Map.Entry<String, JsonNode>> RECEIVED = new CopyOnWriteArrayList<>();
    /** listing id → how many more posts for it the stand-in refuses with 500. */
    private static final Map<String, AtomicInteger> REFUSE = new ConcurrentHashMap<>();
    private static final HttpServer GA = ga();

    @DynamicPropertySource
    static void gaUrl(DynamicPropertyRegistry registry) {
        registry.add("nivas.analytics.ga-mp.base-url", () -> "http://localhost:" + GA.getAddress().getPort());
    }

    @AfterAll
    static void stopGa() {
        GA.stop(0);
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MeasurementProtocolSender sender;

    RestClient http;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> { })
                .build();
    }

    @Test
    void aListingIsSentOnceOnItsFirstPublishWithNoPersonalData() throws InterruptedException {
        UUID owner = UUID.randomUUID();
        String token = token(owner);
        UUID listing = create(token, Map.of("gaClientId", CLIENT_ID));

        // A draft is not published: nothing goes yet.
        assertThat(sender.sendDue()).isZero();
        assertThat(sentFor(listing)).isEmpty();

        goLive(token, listing);
        await().atMost(Duration.ofSeconds(15)).until(() -> sentFor(listing).size() == 1);
        Map.Entry<String, JsonNode> request = sentFor(listing).getFirst();
        assertThat(request.getKey()).contains("measurement_id=G-TEST0002").contains("api_secret=" + SECRET);
        JsonNode body = request.getValue();
        assertThat(body.path("client_id").asString()).isEqualTo(CLIENT_ID);
        JsonNode event = body.path("events").get(0);
        assertThat(event.path("name").asString()).isEqualTo("listing_published");
        assertThat(event.path("params").path("listing_id").asString()).isEqualTo(listing.toString());
        assertThat(event.path("params").path("listing_type").asString()).isEqualTo("RENT");
        assertThat(event.path("params").path("property_type").asString()).isEqualTo("APARTMENT");
        // Nothing about the seller or the home beyond its id and kind.
        assertThat(body.toString()).doesNotContain(owner.toString()).doesNotContain("Bright 2 BHK")
                .doesNotContain("12.97");
        assertThat(event.path("params").size()).isEqualTo(3);

        // Later polls send nothing more.
        assertThat(sender.sendDue()).isZero();
        Thread.sleep(600);
        assertThat(sentFor(listing)).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT attempts FROM ga_listing_published WHERE listing_id = ?",
                Integer.class, listing)).isEqualTo(1);
    }

    @Test
    void withoutAConsentedClientIdNothingIsKeptOrSent() throws InterruptedException {
        String token = token(UUID.randomUUID());
        UUID none = create(token, null);
        // Not GA's shape (here, an email address): ignored, stored nowhere, sent nowhere.
        UUID bad = create(token, Map.of("gaClientId", "someone@example.com"));
        goLive(token, none);
        Thread.sleep(600);
        for (UUID listing : List.of(none, bad)) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM ga_listing_published WHERE listing_id = ?",
                    Long.class, listing)).isZero();
            assertThat(sentFor(listing)).isEmpty();
        }
    }

    @Test
    void aRefusedPostIsTriedAtMostThreeTimesAndTheSecretIsNeverLogged(CapturedOutput output) {
        UUID owner = UUID.randomUUID();
        String token = token(owner);
        UUID refusedOnce = create(token, Map.of("gaClientId", CLIENT_ID));
        REFUSE.put(refusedOnce.toString(), new AtomicInteger(1));
        goLive(token, refusedOnce);
        await().atMost(Duration.ofSeconds(15)).until(() -> sentFor(refusedOnce).size() == 1);
        assertThat(jdbc.queryForObject("SELECT attempts FROM ga_listing_published WHERE listing_id = ?",
                Integer.class, refusedOnce)).isEqualTo(2);

        String token2 = token(UUID.randomUUID());
        UUID refusedAlways = create(token2, Map.of("gaClientId", CLIENT_ID));
        REFUSE.put(refusedAlways.toString(), new AtomicInteger(Integer.MAX_VALUE));
        goLive(token2, refusedAlways);
        await().atMost(Duration.ofSeconds(15)).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM ga_listing_published WHERE listing_id = ? AND gave_up_at IS NOT NULL",
                Long.class, refusedAlways) == 1);
        assertThat(jdbc.queryForObject("SELECT attempts FROM ga_listing_published WHERE listing_id = ?",
                Integer.class, refusedAlways)).isEqualTo(3);
        assertThat(sentFor(refusedAlways)).isEmpty();

        assertThat(output.getAll()).contains("refused with HTTP 500").contains("giving up")
                .doesNotContain(SECRET);
    }

    private List<Map.Entry<String, JsonNode>> sentFor(UUID listing) {
        return RECEIVED.stream()
                .filter(r -> listing.toString().equals(r.getValue().path("events").path(0).path("params")
                        .path("listing_id").asString()))
                .toList();
    }

    private static String token(UUID owner) {
        return TestTokens.bearer(TestTokens.user(owner, Role.OWNER));
    }

    private UUID create(String token, Map<String, Object> analytics) {
        Map<String, Object> body = new HashMap<>(Map.ofEntries(
                Map.entry("title", "Bright 2 BHK near the metro"),
                Map.entry("description", "Sunny flat, quiet street, five minutes from the station."),
                Map.entry("listingType", "RENT"), Map.entry("propertyType", "APARTMENT"),
                Map.entry("price", 40000), Map.entry("bedrooms", 2), Map.entry("bathrooms", 2),
                Map.entry("carpetAreaSqft", 900), Map.entry("city", "Bengaluru"), Map.entry("state", "Karnataka"),
                Map.entry("latitude", 12.97), Map.entry("longitude", 77.59),
                Map.entry("images", List.of(Map.of("url", "https://cdn.test/1.jpg")))));
        if (analytics != null) {
            body.put("analytics", analytics);
        }
        var created = http.post().uri("/api/v1/properties").header("Authorization", token).body(body)
                .retrieve().toEntity(JsonNode.class);
        assertThat(created.getStatusCode()).as("%s", created.getBody()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString(created.getBody().get("id").asString());
    }

    private void goLive(String token, UUID id) {
        http.patch().uri("/api/v1/properties/{id}/status", id).header("Authorization", token)
                .body(Map.of("status", "PENDING_REVIEW")).retrieve().toBodilessEntity();
        var live = http.patch().uri("/api/v1/properties/{id}/status", id).header("Authorization", token)
                .body(Map.of("status", "ACTIVE")).retrieve().toEntity(String.class);
        assertThat(live.getStatusCode()).as("%s", live.getBody()).isEqualTo(HttpStatus.OK);
    }

    private static HttpServer ga() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.setExecutor(Executors.newFixedThreadPool(4));
            server.createContext("/mp/collect", ListingPublishedMeasurementIT::collect);
            server.start();
            return server;
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static void collect(HttpExchange exchange) throws IOException {
        JsonNode body = JSON.readTree(exchange.getRequestBody().readAllBytes());
        String listing = body.path("events").path(0).path("params").path("listing_id").asString();
        AtomicInteger refusals = REFUSE.get(listing);
        if (refusals != null && refusals.getAndDecrement() > 0) {
            respond(exchange, 500);
            return;
        }
        RECEIVED.add(Map.entry(exchange.getRequestURI().getRawQuery(), body));
        // GA answers 2xx with no body, whatever it thought of the event.
        respond(exchange, 204);
    }

    private static void respond(HttpExchange exchange, int status) throws IOException {
        exchange.sendResponseHeaders(status, -1);
        try (OutputStream out = exchange.getResponseBody()) {
            out.flush();
        }
        exchange.close();
    }
}
