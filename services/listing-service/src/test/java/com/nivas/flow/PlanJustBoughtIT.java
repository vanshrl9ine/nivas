package com.nivas.flow;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

import com.nivas.client.ServiceTokenProvider;
import com.nivas.contracts.identity.Role;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;

/**
 * W3-QA1-BE1-3: a seller publishes straight after buying a plan, before
 * listing's replica has heard of it. Monetization is asked before the publish is
 * refused; when it cannot say, the refusal stands. Monetization is a stand-in.
 */
// A one-second budget (500 ms in production) keeps a loaded build machine from timing out the answers that are
// meant to arrive; the stall below is well past it either way.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "nivas.listing.entitlement-check-timeout=PT1S")
@Import({ Containers.Postgres.class, Containers.Kafka.class, Containers.Redis.class,
        PlanJustBoughtIT.ServiceToken.class })
@ActiveProfiles("test")
@RequiresDocker
class PlanJustBoughtIT {

    private static final String PATH = "/internal/entitlements/";

    /** The listing limit monetization reports, "down" (503) or "slow" (a stall past the time budget). */
    static final AtomicReference<String> ANSWER = new AtomicReference<>();
    static final List<String> ASKED = new CopyOnWriteArrayList<>();
    static final HttpServer MONETIZATION = start();

    static HttpServer start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(PATH, exchange -> {
                String seller = exchange.getRequestURI().getPath().substring(PATH.length());
                String auth = String.valueOf(exchange.getRequestHeaders().getFirst("Authorization"));
                String answer = ANSWER.get();
                ASKED.add(seller);
                if ("slow".equals(answer)) {
                    sleep();
                    answer = "5";
                }
                int status = !auth.startsWith("Bearer ") ? 401 : "down".equals(answer) ? 503 : 200;
                byte[] body = (status != 200 ? "{\"code\":\"unavailable\"}"
                        : "{\"userId\":\"" + seller + "\",\"packageCode\":\"LISTING_" + answer
                                + "\",\"listingLimit\":" + answer + ",\"autoVerify\":false,\"validUntil\":null}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, body.length);
                exchange.getResponseBody().write(body);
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
    static void monetizationService(DynamicPropertyRegistry registry) {
        registry.add("nivas.services.monetization", () -> "http://127.0.0.1:" + MONETIZATION.getAddress().getPort());
    }

    @AfterAll
    static void stopMonetization() {
        MONETIZATION.stop(0);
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

    RestClient http;
    UUID seller;
    String token;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { })
                .build();
        seller = UUID.randomUUID();
        token = TestTokens.bearer(TestTokens.user(seller, Role.OWNER));
        ANSWER.set("down");
    }

    @Test
    void aPlanTheReplicaHasNotHeardOfYetIsHonoured() {
        assertThat(publish(40000).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(ASKED).as("within the plan, monetization is not asked").doesNotContain(seller.toString());

        ANSWER.set("2");
        assertThat(publish(60000).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(ASKED).contains(seller.toString());
        // The replica stays the event's to write.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seller_entitlements WHERE user_id = ?", Long.class,
                seller)).isZero();

        // The new plan is full as well: refused, with its numbers.
        ResponseEntity<JsonNode> full = publish(90000);
        assertThat(full.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(full.getBody().get("code").asString()).isEqualTo("plan_limit_reached");
        assertThat(full.getBody().get("plan").asString()).isEqualTo("LISTING_2");
        assertThat(full.getBody().get("listingsAllowed").asInt()).isEqualTo(2);
        assertThat(full.getBody().get("listingsUsed").asInt()).isEqualTo(2);
    }

    @Test
    void whenMonetizationIsDownOrSlowTheReplicasAnswerStands() {
        assertThat(publish(40000).getStatusCode()).isEqualTo(HttpStatus.OK);
        for (String mode : List.of("down", "slow")) {
            ANSWER.set(mode);
            long started = System.nanoTime();
            ResponseEntity<JsonNode> refused = publish(60000);
            assertThat(refused.getStatusCode()).as(mode).isEqualTo(HttpStatus.CONFLICT);
            assertThat(refused.getBody().get("code").asString()).isEqualTo("plan_limit_reached");
            assertThat(refused.getBody().get("listingsAllowed").asInt()).isEqualTo(1);
            assertThat(Duration.ofNanos(System.nanoTime() - started)).as(mode).isLessThan(Duration.ofMillis(3500));
        }
    }

    /** Creates a listing and takes it as far as it will go; the answer to the publish itself. */
    private ResponseEntity<JsonNode> publish(int price) {
        JsonNode created = http.post().uri("/api/v1/properties").header("Authorization", token)
                .body(listingBody(price)).retrieve().body(JsonNode.class);
        String id = created.get("id").asString();
        assertThat(status(id, "PENDING_REVIEW").getStatusCode()).isEqualTo(HttpStatus.OK);
        return status(id, "ACTIVE");
    }

    private ResponseEntity<JsonNode> status(String id, String status) {
        return http.patch().uri("/api/v1/properties/{id}/status", id).header("Authorization", token)
                .body(Map.of("status", status)).retrieve().toEntity(JsonNode.class);
    }

    private static Map<String, Object> listingBody(int price) {
        return new HashMap<>(Map.ofEntries(
                Map.entry("title", "Bright 2 BHK near the metro"),
                Map.entry("description", "Sunny flat, quiet street, five minutes from the station."),
                Map.entry("listingType", "RENT"), Map.entry("propertyType", "APARTMENT"),
                Map.entry("price", price), Map.entry("bedrooms", 2), Map.entry("bathrooms", 2),
                Map.entry("carpetAreaSqft", 900), Map.entry("city", "Bengaluru"), Map.entry("state", "Karnataka"),
                Map.entry("latitude", 12.97), Map.entry("longitude", 77.59),
                Map.entry("images", List.of(Map.of("url", "https://cdn.test/1.jpg")))));
    }
}
