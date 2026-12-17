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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
 * W3-QA1-BE1-1, DEC-108 (b): a reporter who verified their phone a moment ago
 * still has an unverified row in listing's user replica. Listing then asks
 * identity, so their report counts towards hiding the listing (DEC-15); when
 * identity is down or slow, the replica's answer stands and the report is
 * still taken. Identity is a stand-in here.
 */
// A one-second budget (500 ms in production) keeps a loaded build machine from timing out the answers that are
// meant to arrive; the stall below is well past it either way.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "nivas.listing.identity-check-timeout=PT1S")
@Import({ Containers.Postgres.class, Containers.Kafka.class, Containers.Redis.class,
        ReporterVerificationIT.ServiceToken.class })
@ActiveProfiles("test")
@RequiresDocker
class ReporterVerificationIT {

    static final Duration TIMEOUT = Duration.ofSeconds(30);
    static final AtomicInteger IPS = new AtomicInteger(1);
    static final Pattern PATH = Pattern.compile("/internal/users/([0-9a-f-]{36})/phone-verification");

    /** Users identity knows to have a verified phone. */
    static final Set<UUID> VERIFIED = ConcurrentHashMap.newKeySet();
    /** "up", "down" (503) or "slow" (a stall past the time budget). */
    static final AtomicReference<String> MODE = new AtomicReference<>("up");
    static final List<String> ASKED = new CopyOnWriteArrayList<>();
    static final HttpServer IDENTITY = start();

    static HttpServer start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/internal/users/", exchange -> {
                Matcher path = PATH.matcher(exchange.getRequestURI().getPath());
                String auth = String.valueOf(exchange.getRequestHeaders().getFirst("Authorization"));
                int status;
                String body;
                if (!path.matches() || !"GET".equals(exchange.getRequestMethod())) {
                    status = 404;
                    body = "{\"code\":\"not_found\"}";
                } else if (!auth.startsWith("Bearer ")) {
                    status = 401;
                    body = "{\"code\":\"unauthorized\"}";
                } else {
                    UUID id = UUID.fromString(path.group(1));
                    ASKED.add(id.toString());
                    if ("slow".equals(MODE.get())) {
                        sleep();
                    }
                    status = "down".equals(MODE.get()) ? 503 : 200;
                    body = status == 503 ? "{\"code\":\"unavailable\"}"
                            : "{\"userId\":\"" + id + "\",\"phoneVerified\":" + VERIFIED.contains(id) + "}";
                }
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, bytes.length);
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
    static void identityService(DynamicPropertyRegistry registry) {
        registry.add("nivas.services.identity", () -> "http://127.0.0.1:" + IDENTITY.getAddress().getPort());
    }

    @AfterAll
    static void stopIdentity() {
        IDENTITY.stop(0);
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

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { })
                .build();
        MODE.set("up");
    }

    @Test
    void aReportJustAfterVerifyingCountsOnceIdentityConfirmsIt() {
        UUID listing = live(user(Role.OWNER, true));
        // A replica that already says verified is trusted without asking identity.
        User known = user(Role.SEEKER, true);
        assertThat(report(listing, known)).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(ASKED).doesNotContain(known.id().toString());

        // One whose replica lags: identity confirms the phone, so it counts.
        User justVerified = user(Role.SEEKER, false);
        VERIFIED.add(justVerified.id());
        assertThat(report(listing, justVerified)).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(ASKED).contains(justVerified.id().toString());
        assertThat(storedVerified(listing, justVerified)).isTrue();

        // One identity also says is unverified does not count.
        User unverified = user(Role.SEEKER, false);
        assertThat(report(listing, unverified)).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(storedVerified(listing, unverified)).isFalse();
        assertThat(status(listing)).isEqualTo("ACTIVE");

        // The third verified reporter hides it (DEC-15).
        User third = user(Role.SEEKER, false);
        VERIFIED.add(third.id());
        assertThat(report(listing, third)).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(status(listing)).isEqualTo("PENDING_REVIEW");
    }

    @Test
    void whenIdentityIsDownOrSlowTheReplicasAnswerStands() {
        UUID listing = live(user(Role.OWNER, true));
        MODE.set("down");
        User first = user(Role.SEEKER, false);
        VERIFIED.add(first.id());
        assertThat(report(listing, first)).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(storedVerified(listing, first)).isFalse();

        MODE.set("slow");
        User second = user(Role.SEEKER, false);
        VERIFIED.add(second.id());
        long started = System.nanoTime();
        assertThat(report(listing, second)).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(3500));
        assertThat(storedVerified(listing, second)).isFalse();
        assertThat(status(listing)).isEqualTo("ACTIVE");
    }

    // -- helpers -------------------------------------------------------------

    record User(UUID id, String token) {
    }

    User user(Role role, boolean phoneVerified) {
        UUID id = UUID.randomUUID();
        replicate(id, new UserChanged(id, id + "@example.test", "Asha Rao",
                phoneVerified ? "+919812345678" : null, phoneVerified, role, true));
        await().atMost(TIMEOUT).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM seller_profiles WHERE user_id = ?", Long.class, id) == 1);
        return new User(id, TestTokens.bearer(TestTokens.user(id, role)));
    }

    UUID live(User owner) {
        JsonNode created = http.post().uri("/api/v1/properties").header("Authorization", owner.token())
                .body(listingBody()).retrieve().body(JsonNode.class);
        UUID id = UUID.fromString(created.get("id").asString());
        for (String status : List.of("PENDING_REVIEW", "ACTIVE")) {
            var response = http.patch().uri("/api/v1/properties/{id}/status", id)
                    .header("Authorization", owner.token()).body(Map.of("status", status)).retrieve()
                    .toEntity(String.class);
            assertThat(response.getStatusCode()).as("%s: %s", status, response.getBody()).isEqualTo(HttpStatus.OK);
        }
        return id;
    }

    HttpStatusCode report(UUID listingId, User reporter) {
        int n = IPS.getAndIncrement();
        String ip = "10.9." + (n >> 8 & 255) + "." + (n & 255);
        return http.post().uri("/api/v1/properties/{id}/reports", listingId).header("X-Forwarded-For", ip)
                .header("Authorization", reporter.token()).body(Map.of("reason", "FRAUD_ADVANCE_PAYMENT"))
                .retrieve().toBodilessEntity().getStatusCode();
    }

    boolean storedVerified(UUID listingId, User reporter) {
        return jdbc.queryForObject("SELECT reporter_phone_verified FROM listing_reports "
                + "WHERE property_id = ? AND reporter_user_id = ?", Boolean.class, listingId, reporter.id());
    }

    String status(UUID id) {
        return jdbc.queryForObject("SELECT status FROM properties WHERE id = ?", String.class, id);
    }

    static Map<String, Object> listingBody() {
        return new HashMap<>(Map.ofEntries(
                Map.entry("title", "Bright 2 BHK near the metro"),
                Map.entry("description", "Sunny flat, quiet street, five minutes from the station."),
                Map.entry("listingType", "RENT"), Map.entry("propertyType", "APARTMENT"),
                Map.entry("price", 40000), Map.entry("bedrooms", 2), Map.entry("bathrooms", 2),
                Map.entry("carpetAreaSqft", 900), Map.entry("city", "Bengaluru"), Map.entry("state", "Karnataka"),
                Map.entry("latitude", 12.97), Map.entry("longitude", 77.59),
                Map.entry("images", List.of(Map.of("url", "https://cdn.test/1.jpg")))));
    }

    void replicate(UUID aggregate, Object payload) {
        var envelope = codec.envelope(EventTypes.USER_UPDATED, aggregate.toString(), 1, payload);
        kafka.send(Topics.USER, aggregate.toString(), codec.write(envelope)).join();
    }
}
