package com.nivas.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

import com.nivas.billing.gateway.MockPaymentGateway;
import com.nivas.billing.lifecycle.BillingNoticeJob;
import com.nivas.billing.lifecycle.BillingNotices;
import com.nivas.client.ServiceTokenProvider;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.identity.Role;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.messaging.EventCodec;
import com.nivas.placement.PlacementService;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The delivery report (BE2-18, F-08, UAT-166..168) against a stand-in for
 * analytics-service's {@code /internal/analytics/placements/stats} that answers
 * in the §3.11 shape, the way BE2-16 does.
 */
@RequiresDocker
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import({ Containers.Postgres.class, Containers.Kafka.class, DeliveryReportIT.ServiceToken.class })
class DeliveryReportIT {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final ObjectMapper JSON = new ObjectMapper();

    /** placementId → day → {impressions, clicks, leads, eligible(1/0)}. */
    private static final Map<String, Map<LocalDate, long[]>> FIGURES = new ConcurrentHashMap<>();
    private static final AtomicBoolean ANALYTICS_DOWN = new AtomicBoolean();
    private static final Set<String> AUTHORIZATIONS = ConcurrentHashMap.newKeySet();
    private static final HttpServer ANALYTICS = analytics();

    @DynamicPropertySource
    static void analyticsUrl(DynamicPropertyRegistry registry) {
        registry.add("nivas.services.analytics", () -> "http://localhost:" + ANALYTICS.getAddress().getPort());
    }

    @AfterAll
    static void stopAnalytics() {
        ANALYTICS.stop(0);
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MockPaymentGateway gateway;

    @Autowired
    KafkaTemplate<String, String> kafka;

    @Autowired
    EventCodec codec;

    @Autowired
    BillingNoticeJob noticeJob;

    @Autowired
    PlacementService placementService;

    RestClient http;

    @BeforeEach
    void setUp() {
        ANALYTICS_DOWN.set(false);
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> { })
                .build();
    }

    @Test
    void theBuyerSeesWhatTheirBoostDeliveredAndNobodyElseDoes() {
        UUID seller = UUID.randomUUID();
        UUID listing = UUID.randomUUID();
        String city = "Reportpur-" + UUID.randomUUID().toString().substring(0, 8);
        String scope = com.nivas.common.Slugs.slugify(city);
        JsonNode checkout = buy(seller, listing, city, "BOOST_CITY_HOME");
        String orderId = checkout.path("orderId").asString();
        UUID placement = placementsOf(orderId).getFirst();
        LocalDate today = LocalDate.now(IST);
        // The BE2-16 fixture: 5 impressions, 2 clicks, 1 lead.
        FIGURES.put(placement.toString(), Map.of(today, new long[] { 5, 2, 1, 1 }));

        ResponseEntity<JsonNode> response = get("/api/v1/orders/" + orderId + "/delivery", seller, Role.OWNER);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("private, no-store");
        JsonNode report = response.getBody();
        assertThat(report.path("orderId").asString()).isEqualTo(orderId);
        assertThat(report.path("figuresAvailable").asBoolean()).isTrue();
        assertThat(report.path("refreshedAt").asString()).isNotBlank();
        JsonNode p = report.path("placements").get(0);
        assertThat(p.path("placementId").asString()).isEqualTo(placement.toString());
        assertThat(p.path("surface").asString()).isEqualTo("CITY_HOME_FEATURED");
        assertThat(p.path("surfaceName").asString()).isEqualTo("City home featured");
        assertThat(p.path("scopeKey").asString()).isEqualTo(scope);
        assertThat(p.path("status").asString()).isEqualTo("LIVE");
        assertThat(p.path("impressions").asLong()).isEqualTo(5);
        assertThat(p.path("clicks").asLong()).isEqualTo(2);
        assertThat(p.path("ctr").decimalValue()).isEqualByComparingTo("40.0");
        assertThat(p.path("leads").asLong()).isEqualTo(1);
        assertThat(p.has("sends")).isFalse();
        assertThat(p.path("days")).hasSize(1);
        assertThat(p.path("days").get(0).path("day").asString()).isEqualTo(today.toString());
        assertThat(p.path("ineligibleDays")).isEmpty();
        // Monetization calls analytics as itself.
        assertThat(AUTHORIZATIONS).anySatisfy(a -> assertThat(a).startsWith("Bearer "));

        ResponseEntity<String> csv = http.get().uri("/api/v1/orders/" + orderId + "/delivery.csv")
                .header(HttpHeaders.AUTHORIZATION, bearer(seller, Role.OWNER)).retrieve().toEntity(String.class);
        assertThat(csv.getStatusCode().value()).isEqualTo(200);
        assertThat(csv.getHeaders().getContentType().isCompatibleWith(MediaType.parseMediaType("text/csv"))).isTrue();
        assertThat(csv.getHeaders().getContentDisposition().isAttachment()).isTrue();
        assertThat(csv.getBody().split("\n")).containsExactly("date,surface,scope,impressions,clicks,leads",
                today + ",CITY_HOME_FEATURED," + scope + ",5,2,1");

        // Another seller: it does not exist. An admin: it does.
        UUID other = UUID.randomUUID();
        for (String path : List.of("/api/v1/orders/" + orderId, "/api/v1/orders/" + orderId + "/delivery",
                "/api/v1/orders/" + orderId + "/delivery.csv")) {
            assertThat(status(path, other, Role.OWNER)).as(path).isEqualTo(404);
            assertThat(status(path, UUID.randomUUID(), Role.ADMIN)).as(path).isEqualTo(200);
        }
        assertThat(get("/api/v1/orders/" + orderId + "/delivery", null, null).getStatusCode().value())
                .isEqualTo(401);

        // The seller's own placements, with the same figures.
        JsonNode mine = get("/api/v1/placements/mine", seller, Role.OWNER).getBody();
        assertThat(mine).hasSize(1);
        assertThat(mine.get(0).path("placementId").asString()).isEqualTo(placement.toString());
        assertThat(mine.get(0).path("orderId").asString()).isEqualTo(orderId);
        assertThat(mine.get(0).path("impressions").asLong()).isEqualTo(5);
        assertThat(get("/api/v1/placements/mine?listingId=" + listing, seller, Role.OWNER).getBody()).hasSize(1);
        assertThat(get("/api/v1/placements/mine?listingId=" + UUID.randomUUID(), seller, Role.OWNER).getBody())
                .isEmpty();
        assertThat(get("/api/v1/placements/mine", other, Role.OWNER).getBody()).isEmpty();
    }

    @Test
    void daysTheListingCouldNotBeShownAreListed() {
        UUID seller = UUID.randomUUID();
        JsonNode checkout = buy(seller, UUID.randomUUID(), "Gappur-" + UUID.randomUUID().toString().substring(0, 8),
                "BOOST_CITY_HOME");
        String orderId = checkout.path("orderId").asString();
        UUID placement = placementsOf(orderId).getFirst();
        // As if it had started three days ago.
        jdbc.update("UPDATE placements SET starts_on = starts_on - 3, ends_on = ends_on - 3 WHERE id = ?", placement);
        LocalDate today = LocalDate.now(IST);
        Map<LocalDate, long[]> days = new HashMap<>();
        days.put(today.minusDays(3), new long[] { 10, 1, 0, 1 });
        days.put(today.minusDays(2), new long[] { 0, 0, 0, 0 });
        days.put(today.minusDays(1), new long[] { 0, 0, 0, 0 });
        days.put(today, new long[] { 4, 0, 1, 1 });
        FIGURES.put(placement.toString(), days);

        JsonNode p = get("/api/v1/orders/" + orderId + "/delivery", seller, Role.OWNER).getBody()
                .path("placements").get(0);
        assertThat(p.path("days")).hasSize(4);
        assertThat(p.path("impressions").asLong()).isEqualTo(14);
        assertThat(p.path("clicks").asLong()).isEqualTo(1);
        assertThat(p.path("leads").asLong()).isEqualTo(1);
        assertThat(p.path("ctr").decimalValue()).isEqualByComparingTo("7.1");
        assertThat(p.path("ineligibleDays").toString())
                .isEqualTo("[\"" + today.minusDays(2) + "\",\"" + today.minusDays(1) + "\"]");
        assertThat(p.path("days").get(1).path("eligible").asBoolean()).isFalse();
    }

    @Test
    void anAudienceMaximizerReportsEverySlotItBooked() {
        UUID seller = UUID.randomUUID();
        JsonNode checkout = buy(seller, UUID.randomUUID(), "Maxpur-" + UUID.randomUUID().toString().substring(0, 8),
                "AUDIENCE_MAXIMIZER");
        String orderId = checkout.path("orderId").asString();
        List<UUID> booked = placementsOf(orderId);
        assertThat(booked).hasSize(7);
        booked.forEach(id -> FIGURES.put(id.toString(), Map.of(LocalDate.now(IST), new long[] { 3, 1, 0, 1 })));

        JsonNode report = get("/api/v1/orders/" + orderId + "/delivery", seller, Role.OWNER).getBody();
        assertThat(report.path("placements")).hasSize(7);
        assertThat(report.path("placements")).allSatisfy(p -> assertThat(p.path("impressions").asLong()).isEqualTo(3));
        assertThat(report.path("placements").get(0).path("surface").asString()).isEqualTo("CITY_HOME_FEATURED");
        assertThat(report.path("placements").get(6).path("surface").asString()).isEqualTo("CITY_HOME_HERO");
    }

    @Test
    void anAlertSponsorshipCountsItsSends() {
        UUID seller = UUID.randomUUID();
        JsonNode checkout = buy(seller, UUID.randomUUID(), "Alertpur-" + UUID.randomUUID().toString().substring(0, 8),
                "BOOST_CITY_HOME");
        String orderId = checkout.path("orderId").asString();
        UUID listing = UUID.fromString(checkout.path("propertyId").asString());
        // ALERT_EMAIL is not on sale in this profile; book one onto the same order directly.
        UUID alert = jdbc.queryForObject("""
                INSERT INTO placements (property_id, order_id, package_id, surface, scope_key, slot_index,
                    starts_on, ends_on)
                SELECT ?, ?::uuid, id, 'ALERT_EMAIL', '', 0, CAST(? AS date), CAST(? AS date) + 7
                FROM packages WHERE code = 'ALERT_SPONSOR'
                RETURNING id
                """, UUID.class, listing, orderId, LocalDate.now(IST).toString(), LocalDate.now(IST).toString());
        FIGURES.put(alert.toString(), Map.of(LocalDate.now(IST), new long[] { 120, 9, 2, 1 }));

        JsonNode sponsor = null;
        for (JsonNode p : get("/api/v1/orders/" + orderId + "/delivery", seller, Role.OWNER).getBody()
                .path("placements")) {
            if ("ALERT_EMAIL".equals(p.path("surface").asString())) {
                sponsor = p;
            }
        }
        assertThat(sponsor).isNotNull();
        assertThat(sponsor.path("sends").asLong()).isEqualTo(120);
        assertThat(sponsor.path("clicks").asLong()).isEqualTo(9);
        jdbc.update("UPDATE placements SET status = 'CANCELLED' WHERE id = ?", alert);
    }

    @Test
    void withoutAnalyticsTheReportStillAnswersAndSaysSo() {
        UUID seller = UUID.randomUUID();
        JsonNode checkout = buy(seller, UUID.randomUUID(), "Downpur-" + UUID.randomUUID().toString().substring(0, 8),
                "BOOST_CITY_HOME");
        String orderId = checkout.path("orderId").asString();
        ANALYTICS_DOWN.set(true);

        ResponseEntity<JsonNode> response = get("/api/v1/orders/" + orderId + "/delivery", seller, Role.OWNER);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody().path("figuresAvailable").asBoolean()).isFalse();
        JsonNode p = response.getBody().path("placements").get(0);
        assertThat(p.path("status").asString()).isEqualTo("LIVE");
        assertThat(p.path("impressions").isNull() || p.path("impressions").isMissingNode()).isTrue();
        assertThat(status("/api/v1/orders/" + orderId + "/delivery.csv", seller, Role.OWNER)).isEqualTo(503);
    }

    // -- helpers ------------------------------------------------------------------------

    /**
     * BE2-22: a boost is announced when it starts, once, and when it ends, once, with what it delivered over
     * the days it ran (F-08 totals).
     */
    @Test
    void aBoostIsAnnouncedWhenItStartsAndWhenItEndsWithWhatItDelivered() {
        UUID seller = UUID.randomUUID();
        UUID listing = UUID.randomUUID();
        String city = "Noticepur-" + UUID.randomUUID().toString().substring(0, 8);
        String orderId = buy(seller, listing, city, "BOOST_CITY_HOME").path("orderId").asString();
        UUID placement = placementsOf(orderId).getFirst();

        noticeJob.boostsStarted();
        noticeJob.boostsStarted();
        List<JsonNode> started = notices(seller, BillingNotices.BOOST_STARTED);
        assertThat(started).hasSize(1);
        JsonNode params = started.getFirst().path("params");
        assertThat(params.path("listingTitle").asString()).isEqualTo("A test home");
        assertThat(params.path("listingId").asString()).isEqualTo(listing.toString());
        assertThat(params.path("surface").asString()).isEqualTo("City home featured");
        assertThat(params.path("orderId").asString()).isEqualTo(orderId);
        assertThat(params.path("endsOn").asString()).isEqualTo(jdbc.queryForObject(
                "SELECT ends_on::text FROM placements WHERE id = ?", String.class, placement));
        assertThat(notices(seller, BillingNotices.BOOST_ENDED)).isEmpty();

        // It ran for five days and ended today; today's figures are not its own.
        LocalDate today = LocalDate.now(IST);
        jdbc.update("UPDATE placements SET starts_on = ?, ends_on = ? WHERE id = ?", today.minusDays(5), today,
                placement);
        FIGURES.put(placement.toString(), Map.of(today.minusDays(3), new long[] { 5, 2, 1, 1 },
                today.minusDays(1), new long[] { 3, 1, 0, 1 }, today, new long[] { 100, 50, 9, 1 }));
        placementService.expireFinished();
        noticeJob.boostsEnded();
        noticeJob.boostsEnded();

        List<JsonNode> ended = notices(seller, BillingNotices.BOOST_ENDED);
        assertThat(ended).hasSize(1);
        JsonNode totals = ended.getFirst().path("params");
        assertThat(totals.path("impressions").asString()).isEqualTo("8");
        assertThat(totals.path("clicks").asString()).isEqualTo("3");
        assertThat(totals.path("leads").asString()).isEqualTo("1");
        assertThat(totals.path("endedOn").asString()).isEqualTo(today.toString());
        assertThat(totals.path("surface").asString()).isEqualTo("City home featured");
        assertThat(ended.getFirst().toString()).doesNotContain("seeker", "phone", "email");
    }

    /** BE2-22: without analytics the end notice waits a day for the figures, then goes without them. */
    @Test
    void anEndNoticeWaitsADayForFiguresThenGoesWithoutThem() {
        UUID seller = UUID.randomUUID();
        UUID listing = UUID.randomUUID();
        String city = "Quietpur-" + UUID.randomUUID().toString().substring(0, 8);
        String orderId = buy(seller, listing, city, "BOOST_CITY_HOME").path("orderId").asString();
        UUID placement = placementsOf(orderId).getFirst();
        LocalDate today = LocalDate.now(IST);
        jdbc.update("UPDATE placements SET starts_on = ?, ends_on = ? WHERE id = ?", today.minusDays(4), today,
                placement);
        placementService.expireFinished();

        ANALYTICS_DOWN.set(true);
        noticeJob.boostsEnded();
        assertThat(notices(seller, BillingNotices.BOOST_ENDED)).isEmpty();

        // Three days on, still nothing from analytics.
        jdbc.update("UPDATE placements SET starts_on = ?, ends_on = ? WHERE id = ?", today.minusDays(7),
                today.minusDays(3), placement);
        noticeJob.boostsEnded();
        List<JsonNode> ended = notices(seller, BillingNotices.BOOST_ENDED);
        assertThat(ended).hasSize(1);
        assertThat(ended.getFirst().path("params").has("impressions")).isFalse();
        assertThat(ended.getFirst().path("params").path("listingTitle").asString()).isEqualTo("A test home");
    }

    private List<JsonNode> notices(UUID user, String template) {
        return jdbc.queryForList("SELECT payload::text FROM outbox_events WHERE event_type = ? AND aggregate_id = ?",
                String.class, EventTypes.NOTIFICATION_REQUESTED, user.toString()).stream()
                .map(row -> JSON.readTree(row).path("payload"))
                .filter(payload -> template.equals(payload.path("template").asString()))
                .filter(payload -> "IN_APP".equals(payload.path("channel").asString()))
                .toList();
    }

    private JsonNode buy(UUID seller, UUID listing, String city, String packageCode) {
        publishListing(listing, seller, city);
        await().atMost(Duration.ofSeconds(30)).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM listing_ref WHERE id = ?", Long.class, listing) == 1);
        ResponseEntity<JsonNode> checkout = http.post().uri("/api/v1/checkout")
                .header(HttpHeaders.AUTHORIZATION, bearer(seller, Role.OWNER))
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("packageCode", packageCode, "propertyId", listing.toString()))
                .retrieve().toEntity(JsonNode.class);
        assertThat(checkout.getStatusCode().value()).as("%s", checkout.getBody()).isEqualTo(201);
        String body = """
                {"id":"%s","event":"payment.captured","payload":{"payment":{"entity":\
                {"id":"pay_%s","order_id":"%s"}}}}"""
                .formatted("evt_" + UUID.randomUUID(), UUID.randomUUID().toString().substring(0, 12),
                        checkout.getBody().path("gatewayOrderId").asString());
        ResponseEntity<JsonNode> paid = http.post().uri("/api/v1/payments/webhook")
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Nivas-Signature", gateway.signForTesting(body))
                .body(body).retrieve().toEntity(JsonNode.class);
        assertThat(paid.getBody().path("fulfilled").asBoolean()).as("%s", paid.getBody()).isTrue();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("orderId", checkout.getBody().path("orderId").asString());
        result.put("propertyId", listing.toString());
        return JSON.valueToTree(result);
    }

    private List<UUID> placementsOf(String orderId) {
        return jdbc.queryForList("SELECT id FROM placements WHERE order_id = ?::uuid ORDER BY surface DESC, slot_index",
                UUID.class, orderId);
    }

    private ResponseEntity<JsonNode> get(String path, UUID user, Role role) {
        var request = http.get().uri(path);
        if (user != null) {
            request = request.header(HttpHeaders.AUTHORIZATION, bearer(user, role));
        }
        return request.retrieve().toEntity(JsonNode.class);
    }

    private int status(String path, UUID user, Role role) {
        return http.get().uri(path).header(HttpHeaders.AUTHORIZATION, bearer(user, role))
                .retrieve().toBodilessEntity().getStatusCode().value();
    }

    private static String bearer(UUID user, Role role) {
        return TestTokens.bearer(TestTokens.user(user, role));
    }

    private void publishListing(UUID id, UUID owner, String city) {
        Instant now = Instant.now();
        ListingSnapshot snapshot = new ListingSnapshot(id, 1, owner, PropertyStatus.ACTIVE,
                "A test home", null, null, null, null, null, null, null, List.of(),
                null, null, null, null, null, null, null, null,
                new BigDecimal("5000000"), null, null, null, null, false,
                null, "test-locality", "Test Locality", city, "Karnataka", null, null, null, null,
                null, false, 0, 0, null, 0,
                null, now, null, now, now);
        kafka.send(Topics.LISTING, id.toString(),
                codec.write(codec.envelope(EventTypes.LISTING_CHANGED, id.toString(), 1, snapshot))).join();
    }

    /** analytics-service's stats endpoint, answering every day in the range (zeros unless set). */
    private static HttpServer analytics() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/internal/analytics/placements/stats", DeliveryReportIT::stats);
            server.start();
            return server;
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static void stats(HttpExchange exchange) throws IOException {
        String authorization = exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (ANALYTICS_DOWN.get() || authorization == null) {
            respond(exchange, ANALYTICS_DOWN.get() ? 500 : 401, "{}");
            return;
        }
        AUTHORIZATIONS.add(authorization);
        Map<String, String> query = new HashMap<>();
        for (String pair : exchange.getRequestURI().getRawQuery().split("&")) {
            String[] kv = pair.split("=", 2);
            query.put(kv[0], URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
        }
        LocalDate from = LocalDate.parse(query.get("from"));
        LocalDate to = LocalDate.parse(query.get("to"));
        List<Map<String, Object>> out = new ArrayList<>();
        for (String id : query.get("ids").split(",")) {
            Map<LocalDate, long[]> figures = FIGURES.getOrDefault(id, Map.of());
            List<Map<String, Object>> days = new ArrayList<>();
            for (LocalDate day = from; !day.isAfter(to); day = day.plusDays(1)) {
                long[] f = figures.getOrDefault(day, new long[] { 0, 0, 0, 1 });
                days.add(Map.of("day", day.toString(), "impressions", f[0], "clicks", f[1], "leads", f[2],
                        "eligible", f[3] == 1));
            }
            out.add(Map.of("placementId", id, "days", days));
        }
        respond(exchange, 200, JSON.writeValueAsString(out));
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ServiceToken {
        @Bean
        ServiceTokenProvider serviceTokenProvider() {
            return () -> TestTokens.service("monetization-service");
        }
    }
}
