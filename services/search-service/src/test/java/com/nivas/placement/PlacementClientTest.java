package com.nivas.placement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import com.nivas.client.ServiceClientProperties;
import com.nivas.client.ServiceClients;
import com.nivas.client.ServiceTokenProvider;
import com.nivas.promoted.PromotedProperties;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * The monetization read behind promoted serving (BE2-14/BE2-15): the
 * {@code placements[]} of {@code /internal/placements/live} are read, the
 * promoted read gives up after its own short timeout, and the home read never
 * throws. A JDK HTTP server stands in for monetization.
 */
class PlacementClientTest {

    private static final UUID PLACEMENT = UUID.fromString("7a110000-0000-4000-8000-000000000003");
    private static final UUID LISTING = UUID.fromString("5a7e0000-0000-4000-8000-000000000003");

    private HttpServer server;
    private final AtomicLong delayMillis = new AtomicLong();
    private final AtomicReference<String> lastQuery = new AtomicReference<>();
    private final AtomicReference<String> lastAuthorization = new AtomicReference<>();
    private PlacementClient client;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/placements/live", exchange -> {
            lastQuery.set(exchange.getRequestURI().getQuery());
            lastAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            sleep(delayMillis.get());
            respond(exchange, """
                    {"surface":"SEARCH_TOP","scope":"bengaluru","listingIds":["%s"],
                     "placements":[{"placementId":"%s","listingId":"%s","slotIndex":1,"endsOn":"2027-01-15"}],
                     "takenOver":false}""".formatted(LISTING, PLACEMENT, LISTING));
        });
        server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        server.start();

        ServiceClientProperties properties = new ServiceClientProperties(
                new ServiceClientProperties.Client("search-service", "x", "http://127.0.0.1:1/token"),
                Map.of("monetization", "http://127.0.0.1:" + server.getAddress().getPort()),
                new ServiceClientProperties.Timeouts(Duration.ofSeconds(1), Duration.ofSeconds(3)));
        ServiceTokenProvider tokens = () -> "test-token";
        client = new PlacementClient(new ServiceClients(RestClient.builder(), properties, tokens),
                RestClient.builder(), properties, tokens,
                new PromotedProperties(Duration.ofMillis(300), Duration.ofSeconds(30)));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void readsEachServedPlacement() {
        PlacementClient.LivePlacements live = client.liveWithin("SEARCH_TOP", "bengaluru");
        assertThat(live.listingIds()).containsExactly(LISTING);
        assertThat(live.placements()).containsExactly(
                new PlacementClient.LivePlacement(PLACEMENT, LISTING, 1, LocalDate.parse("2027-01-15")));
        assertThat(lastQuery.get()).isEqualTo("surface=SEARCH_TOP&scope=bengaluru");
        assertThat(lastAuthorization.get()).isEqualTo("Bearer test-token");

        client.liveWithin("ALERT_EMAIL", null);
        assertThat(lastQuery.get()).isEqualTo("surface=ALERT_EMAIL");
    }

    @Test
    void thePromotedReadGivesUpAfterItsOwnTimeoutWhileTheHomeReadWaits() {
        delayMillis.set(1_000);
        long started = System.nanoTime();
        assertThatThrownBy(() -> client.liveWithin("SEARCH_TOP", "bengaluru")).isInstanceOf(RuntimeException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(900));

        // The home pages keep the ordinary timeout and never throw.
        assertThat(client.live("SEARCH_TOP", "bengaluru").placements()).hasSize(1);
    }

    @Test
    void theHomeReadFallsBackToNothingWhenMonetizationIsDown() {
        server.stop(0);
        PlacementClient.LivePlacements live = client.live("CITY_HOME_HERO", "bengaluru");
        assertThat(live.listingIds()).isEmpty();
        assertThat(live.placements()).isEmpty();
        assertThat(live.takenOver()).isFalse();
    }

    private static void sleep(long millis) {
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static void respond(HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        } catch (IOException ignored) {
            // The client gave up first; that is the point of one test.
        }
    }
}
