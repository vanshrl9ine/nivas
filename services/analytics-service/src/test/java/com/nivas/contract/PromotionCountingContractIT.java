package com.nivas.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.InvocationInterceptor;
import org.junit.jupiter.api.extension.ReflectiveInvocationContext;
import org.opentest4j.TestAbortedException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.RestClient;

import com.nivas.common.SignedTokens;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.identity.Role;
import com.nivas.contracts.listing.AddressVisibility;
import com.nivas.contracts.listing.ContactPreference;
import com.nivas.contracts.listing.ListingType;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.contracts.listing.PropertyType;
import com.nivas.contracts.listing.SellerType;
import com.nivas.messaging.EventCodec;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Launch contract for counting promoted impressions and clicks (backlog §3.11, BE2-16; QA1-E, written red first).
 *
 * <p>Tokens are signed with the development promo secret exactly as search-service signs them (§3.0.3). Counts
 * are read back through the internal stats endpoint monetization uses for delivery reports. The per-IP flood
 * test runs last: it spends the test IP's budget.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import({ Containers.Postgres.class, Containers.Kafka.class })
@RequiresDocker
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@ExtendWith(PromotionCountingContractIT.Pending.class)
class PromotionCountingContractIT {

    static final ObjectMapper JSON = new ObjectMapper();
    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    static final String BROWSER = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36";
    static final SignedTokens TOKENS = SignedTokens.withDevSecrets(Clock.systemUTC());

    /**
     * The beacon's per-IP limit lives in Redis (§3.11). analytics-service has no Redis connection yet, so the
     * container is plain and its address is offered through the standard properties, unused until BE2-16.
     */
    static final org.testcontainers.containers.GenericContainer<?> REDIS =
            new org.testcontainers.containers.GenericContainer<>(Containers.REDIS_IMAGE).withExposedPorts(6379);

    @org.springframework.test.context.DynamicPropertySource
    static void redis(org.springframework.test.context.DynamicPropertyRegistry r) {
        REDIS.start();
        r.add("spring.data.redis.host", REDIS::getHost);
        r.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    @LocalServerPort
    int port;

    @Autowired
    KafkaTemplate<String, String> kafka;

    @Autowired
    EventCodec codec;

    RestClient http;
    UUID owner;
    UUID listing;
    String placement;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { })
                .build();
        owner = UUID.randomUUID();
        listing = UUID.randomUUID();
        placement = UUID.randomUUID().toString();
        publish(listing, owner, 1, PropertyStatus.ACTIVE);
    }

    /** UAT-144: a signed batch is accepted and each (page view, placement, type) counts once. */
    @Test
    @Order(1)
    void eachPageViewCountsOnce() {
        String token = token(placement, listing);
        String pageView = UUID.randomUUID().toString();
        var batch = batch(pageView, token, "IMPRESSION", token, "CLICK");
        assertThat(events(batch, null).getStatusCode().value()).isEqualTo(202);
        assertThat(events(batch, null).getStatusCode().value()).as("redelivery").isEqualTo(202);
        awaitDay(placement, 1, 1);
        assertThat(today(placement).get("impressions").asLong()).isEqualTo(1);
    }

    /** UAT-145: one forged token fails the whole batch; nothing in it is counted. */
    @Test
    @Order(2)
    void aForgedTokenRejectsTheWholeBatch() {
        String good = token(placement, listing);
        String forged = good.substring(0, good.lastIndexOf('.') + 1) + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
        assertProblem(events(batch(UUID.randomUUID().toString(), good, "IMPRESSION", forged, "IMPRESSION"), null),
                400, "invalid_token");
        String unsub = TOKENS.sign(SignedTokens.UNSUBSCRIBE, Map.of("s", "x"), Duration.ofDays(1));
        assertProblem(events(batch(UUID.randomUUID().toString(), unsub, "IMPRESSION"), null), 400, "invalid_token");
        String expired = SignedTokens.withDevSecrets(Clock.offset(Clock.systemUTC(), Duration.ofDays(-3)))
                .sign(SignedTokens.PROMO, claims(placement, listing), SignedTokens.PROMO_WEB_TTL);
        assertProblem(events(batch(UUID.randomUUID().toString(), expired, "IMPRESSION"), null), 400, "invalid_token");

        // A marker proves the earlier batches were processed and counted nothing.
        assertThat(events(batch(UUID.randomUUID().toString(), good, "IMPRESSION"), null).getStatusCode().value())
                .isEqualTo(202);
        awaitDay(placement, 1, 0);
    }

    /** §3.11: more than ten events or a malformed page view id is a bad request. */
    @Test
    @Order(3)
    void malformedBatchesAreRejected() {
        String token = token(placement, listing);
        List<Map<String, String>> eleven = new ArrayList<>();
        for (int i = 0; i < 11; i++) {
            eleven.add(Map.of("token", token, "type", "IMPRESSION"));
        }
        assertProblem(events(Map.of("pageViewId", UUID.randomUUID().toString(), "events", eleven), null), 400,
                "invalid_parameter");
        assertProblem(events(batch("not-a-uuid", token, "IMPRESSION"), null), 400, "invalid_parameter");
    }

    /** UAT-147: bots and the seller viewing their own promotion are accepted but never counted. */
    @Test
    @Order(4)
    void botsAndSelfViewsAreNotCounted() {
        String token = token(placement, listing);
        var bot = http.post().uri("/api/v1/analytics/promotion-events")
                .header("User-Agent", "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)")
                .body(batch(UUID.randomUUID().toString(), token, "IMPRESSION")).retrieve().toEntity(String.class);
        assertThat(bot.getStatusCode().value()).isEqualTo(202);
        String self = TestTokens.bearer(TestTokens.user(owner, Role.OWNER));
        assertThat(events(batch(UUID.randomUUID().toString(), token, "IMPRESSION"), self).getStatusCode().value())
                .isEqualTo(202);
        assertThat(events(batch(UUID.randomUUID().toString(), token, "IMPRESSION"), null).getStatusCode().value())
                .isEqualTo(202);
        awaitDay(placement, 1, 0);
    }

    /** UAT-148: a click link resolves LIVE, counts once per token per 10 minutes, and HEAD is not a click. */
    @Test
    @Order(5)
    void clickLinksResolveAndCountOnce() {
        String token = token(placement, listing);
        ResponseEntity<String> head = click(token, "HEAD");
        assertThat(head.getStatusCode().value()).isEqualTo(200);
        ResponseEntity<String> first = click(token, "GET");
        assertThat(first.getStatusCode().value()).as(first.getBody()).isEqualTo(200);
        JsonNode live = JSON.readTree(first.getBody());
        assertThat(live.get("state").asString()).isEqualTo("LIVE");
        assertThat(live.get("ref").asString()).isEqualTo("k7m2x9qa");
        assertThat(live.get("slug").asString()).isEqualTo("2-bhk-apartment-for-rent-in-koramangala-bengaluru");
        assertThat(live.get("citySlug").asString()).isEqualTo("bengaluru");
        assertThat(click(token, "GET").getStatusCode().value()).isEqualTo(200);
        awaitDay(placement, 0, 1);

        publish(listing, owner, 2, PropertyStatus.ARCHIVED);
        JsonNode gone = await().atMost(Duration.ofSeconds(30)).until(
                () -> JSON.readTree(click(token(placement, listing), "GET").getBody()),
                b -> "GONE".equals(b.path("state").asString("")));
        assertThat(gone.get("citySlug").asString()).isEqualTo("bengaluru");
        assertThat(gone.has("ref")).isFalse();
        assertProblem(click("v1.bm9wZQ.bm9wZQ", "GET"), 400, "invalid_token");
    }

    /** §3.11: past 120 events a minute from one IP, events are dropped silently. */
    @Test
    @Order(99)
    void floodsFromOneIpAreCappedAt120AMinute() {
        String token = token(placement, listing);
        for (int i = 0; i < 15; i++) {
            List<Map<String, String>> ten = new ArrayList<>();
            for (int j = 0; j < 10; j++) {
                ten.add(Map.of("token", token, "type", "IMPRESSION"));
            }
            // Ten events of one page view on one placement dedupe to one; so use a page view per event.
            for (Map<String, String> e : ten) {
                assertThat(events(Map.of("pageViewId", UUID.randomUUID().toString(), "events", List.of(e)), null)
                        .getStatusCode().value()).isEqualTo(202);
            }
        }
        await().atMost(Duration.ofSeconds(30)).until(() -> today(placement).get("impressions").asLong() > 0);
        assertThat(today(placement).get("impressions").asLong()).isBetween(1L, 120L);
    }

    // ------------------------------------------------------------------------------------------ helpers

    private ResponseEntity<String> events(Object body, String bearer) {
        var spec = http.post().uri("/api/v1/analytics/promotion-events").header("User-Agent", BROWSER).body(body);
        if (bearer != null) {
            spec.header("Authorization", bearer);
        }
        return spec.retrieve().toEntity(String.class);
    }

    private ResponseEntity<String> click(String token, String method) {
        return http.post().uri("/api/v1/analytics/promotion-clicks").header("X-Nivas-Edge-Trusted", "true")
                .body(Map.of("token", token, "userAgent", BROWSER, "secFetchUser", "?1", "method", method))
                .retrieve().toEntity(String.class);
    }

    private static Map<String, Object> batch(String pageView, String... tokenTypePairs) {
        List<Map<String, String>> events = new ArrayList<>();
        for (int i = 0; i < tokenTypePairs.length; i += 2) {
            events.add(Map.of("token", tokenTypePairs[i], "type", tokenTypePairs[i + 1]));
        }
        return Map.of("pageViewId", pageView, "events", events);
    }

    private static Map<String, Object> claims(String placementId, UUID listingId) {
        return Map.of("p", placementId, "s", "SEARCH_TOP", "l", listingId.toString(), "k", "bengaluru", "n", 1,
                "c", "WEB");
    }

    private static String token(String placementId, UUID listingId) {
        return TOKENS.sign(SignedTokens.PROMO, claims(placementId, listingId), SignedTokens.PROMO_WEB_TTL);
    }

    private JsonNode today(String placementId) {
        String day = LocalDate.now(IST).toString();
        JsonNode stats = http.get().uri("/internal/analytics/placements/stats?ids={id}&from={d}&to={d}",
                        placementId, day, day)
                .header("Authorization", TestTokens.bearer(TestTokens.service("monetization-service")))
                .retrieve().body(JsonNode.class);
        assertThat(stats).as("internal placement stats").isNotNull();
        for (JsonNode p : stats) {
            if (placementId.equals(p.path("placementId").asString(""))) {
                for (JsonNode d : p.get("days")) {
                    if (day.equals(d.path("day").asString(""))) {
                        return d;
                    }
                }
            }
        }
        return JSON.readTree("{\"impressions\":0,\"clicks\":0,\"leads\":0}");
    }

    private void awaitDay(String placementId, long impressions, long clicks) {
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            JsonNode d = today(placementId);
            assertThat(d.get("impressions").asLong()).as("impressions").isEqualTo(impressions);
            assertThat(d.get("clicks").asLong()).as("clicks").isEqualTo(clicks);
        });
    }

    static void assertProblem(ResponseEntity<String> r, int status, String code) {
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(status);
        assertThat(String.valueOf(r.getHeaders().getContentType())).startsWith("application/problem+json");
        assertThat(JSON.readTree(r.getBody()).path("code").asString("")).as(r.getBody()).isEqualTo(code);
    }

    private void publish(UUID id, UUID ownerId, long version, PropertyStatus status) {
        Instant now = Instant.now();
        var s = new ListingSnapshot(id, version, ownerId, status, "Bright 2 BHK near the metro", "Sunny and quiet.",
                ListingType.RENT, PropertyType.APARTMENT, null, null, null, null, List.of(), (short) 2, (short) 2,
                null, null, null, null, 900, null, new BigDecimal("40000"), null, null, null, null, false, null,
                "bengaluru-koramangala", "Koramangala", "Bengaluru", "Karnataka", "560034", null, null, null, null,
                false, 0, 1, null, 70, null, now, null, now, now, "k7m2x9qa",
                "2-bhk-apartment-for-rent-in-koramangala-bengaluru", "bengaluru", "koramangala", SellerType.OWNER,
                AddressVisibility.PUBLIC, ContactPreference.PHONE_AND_ENQUIRY, false);
        kafka.send(Topics.LISTING, id.toString(),
                codec.write(codec.envelope(EventTypes.LISTING_CHANGED, id.toString(), version, s))).join();
    }

    /** Red-first contract tests (QA1-E, DEC-33): see scripts/contract/it-pending.properties. */
    static final class Pending implements InvocationInterceptor {

        private static final Properties LIST = load();
        private static final boolean STRICT = Boolean.parseBoolean(System.getProperty("nivas.pending.strict",
                String.valueOf(System.getenv("NIVAS_PENDING_STRICT"))));

        @Override
        public void interceptTestMethod(Invocation<Void> invocation, ReflectiveInvocationContext<Method> call,
                ExtensionContext context) throws Throwable {
            String id = context.getRequiredTestClass().getSimpleName() + "." + context.getRequiredTestMethod().getName();
            String ticket = waitingOn(id);
            if (ticket == null) {
                invocation.proceed();
                return;
            }
            try {
                invocation.proceed();
            } catch (TestAbortedException e) {
                throw e;
            } catch (AssertionError | RuntimeException e) {
                if (STRICT) {
                    throw e;
                }
                String why = String.valueOf(e.getMessage()).replaceAll("\\s+", " ");
                throw new TestAbortedException("PENDING " + id + " waiting on " + ticket + ": "
                        + why.substring(0, Math.min(400, why.length())), e);
            }
            String fixed = "FIXED " + id + " passes but is listed as waiting on " + ticket
                    + ": delete its line in scripts/contract/it-pending.properties";
            if (STRICT) {
                throw new AssertionError(fixed);
            }
            System.out.println(fixed);
        }

        static String waitingOn(String id) {
            String best = null;
            for (String key : LIST.stringPropertyNames()) {
                boolean match = key.equals(id) || (key.endsWith("*") && id.startsWith(key.substring(0, key.length() - 1)));
                if (match && (best == null || key.length() > best.length())) {
                    best = key;
                }
            }
            return best == null ? null : LIST.getProperty(best);
        }

        private static Properties load() {
            Properties p = new Properties();
            for (Path dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
                Path file = dir.resolve("scripts/contract/it-pending.properties");
                if (Files.isRegularFile(file)) {
                    try (var in = Files.newBufferedReader(file)) {
                        p.load(in);
                    } catch (java.io.IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                    break;
                }
            }
            return p;
        }
    }
}
