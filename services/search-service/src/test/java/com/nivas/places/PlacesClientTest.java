package com.nivas.places;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import com.nivas.client.ServiceClientProperties;
import com.nivas.client.ServiceClients;
import com.nivas.client.ServiceTokenProvider;
import com.nivas.places.PlacesClient.CityLookup.Status;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * BE2-02: the places directory resolves slugs, names and aliases, refuses
 * inactive and unknown cities, and keeps serving its last copy when
 * listing-service fails. A JDK HTTP server stands in for listing-service's
 * {@code /internal/places} (backlog §3.1, with {@code aliases}). Its public
 * resolver is stood in too, only to prove it is never called (B2-W1-1).
 */
class PlacesClientTest {

    private static final String DIRECTORY = """
            {"version":12,
             "cities":[{"slug":"bengaluru","name":"Bengaluru","state":"Karnataka","active":true},
                       {"slug":"new-delhi","name":"New Delhi","state":"Delhi","active":true},
                       {"slug":"shimla","name":"Shimla","state":"Himachal Pradesh","active":false}],
             "localities":[{"slug":"bengaluru-koramangala","urlSlug":"koramangala","name":"Koramangala",
                            "citySlug":"bengaluru","latitude":12.935,"longitude":77.625}],
             "aliases":[{"alias":"bangalore","citySlug":"bengaluru"},{"alias":"delhi","citySlug":"new-delhi"},
                        {"alias":"simla","citySlug":"shimla"},{"alias":"nowhere","citySlug":"gone-city"}]}""";

    private HttpServer server;
    private final AtomicInteger directoryStatus = new AtomicInteger(200);
    private final AtomicInteger directoryCalls = new AtomicInteger();
    private final AtomicInteger resolverCalls = new AtomicInteger();
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-16T10:00:00Z"));
    private PlacesClient places;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/places", exchange -> {
            directoryCalls.incrementAndGet();
            respond(exchange, directoryStatus.get(), directoryStatus.get() == 200 ? DIRECTORY : "{}");
        });
        server.createContext("/api/v1/places/resolve", exchange -> {
            resolverCalls.incrementAndGet();
            String query = exchange.getRequestURI().getQuery();
            if ("city=bangalore".equals(query)) {
                respond(exchange, 200, "{\"state\":\"MOVED\",\"city\":{\"slug\":\"bengaluru\"},\"locality\":null}");
            } else {
                respond(exchange, 404, "{\"code\":\"place_not_found\"}");
            }
        });
        server.start();

        ServiceClientProperties properties = new ServiceClientProperties(
                new ServiceClientProperties.Client("search-service", "x", "http://127.0.0.1:1/token"),
                Map.of("listing", "http://127.0.0.1:" + server.getAddress().getPort()),
                new ServiceClientProperties.Timeouts(Duration.ofSeconds(1), Duration.ofSeconds(2)));
        ServiceTokenProvider tokens = new ServiceTokenProvider() {
            @Override
            public String token() {
                return "test-token";
            }

            @Override
            public void invalidate() {
            }
        };
        Clock clock = new Clock() {
            @Override
            public java.time.ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };
        places = new PlacesClient(new ServiceClients(RestClient.builder(), properties, tokens), clock,
                Duration.ofMinutes(5));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void slugNameAndAnyCaseResolveToTheCanonicalCity() {
        for (String spelling : new String[] { "bengaluru", "Bengaluru", "BENGALURU", " bengaluru " }) {
            PlacesClient.CityLookup lookup = places.resolveCity(spelling);
            assertThat(lookup.status()).as(spelling).isEqualTo(Status.FOUND);
            assertThat(lookup.city().slug()).isEqualTo("bengaluru");
            assertThat(lookup.city().name()).isEqualTo("Bengaluru");
        }
        assertThat(places.resolveCity("New Delhi").city().slug()).isEqualTo("new-delhi");
        assertThat(places.resolveCity("new-delhi").city().name()).isEqualTo("New Delhi");
        assertThat(resolverCalls).hasValue(0);
        assertThat(directoryCalls).hasValue(1);
    }

    @Test
    void anAliasResolvesFromTheDirectoryWithNoCall() {
        assertThat(places.resolveCity("bangalore").city().slug()).isEqualTo("bengaluru");
        assertThat(places.resolveCity("BANGALORE").city().name()).isEqualTo("Bengaluru");
        assertThat(places.resolveCity("Delhi").city().slug()).isEqualTo("new-delhi");
        assertThat(places.knownCity("bangalore")).hasValueSatisfying(c -> assertThat(c.slug()).isEqualTo("bengaluru"));
        // An alias of an inactive or unknown city is no city.
        assertThat(places.resolveCity("simla").status()).isEqualTo(Status.NOT_FOUND);
        assertThat(places.resolveCity("nowhere").status()).isEqualTo(Status.NOT_FOUND);
        assertThat(resolverCalls).hasValue(0);
        assertThat(directoryCalls).hasValue(1);
    }

    @Test
    void unknownCitiesCostNoCallToAnotherService() {
        for (int i = 0; i < 2_500; i++) {
            assertThat(places.resolveCity("random-town-" + i).status()).isEqualTo(Status.NOT_FOUND);
        }
        assertThat(resolverCalls).hasValue(0);
        assertThat(directoryCalls).hasValue(1);
    }

    @Test
    void unknownAndInactiveCitiesAreNotFound() {
        assertThat(places.resolveCity("atlantis").status()).isEqualTo(Status.NOT_FOUND);
        assertThat(places.resolveCity("qatown18588").status()).isEqualTo(Status.NOT_FOUND);
        assertThat(places.resolveCity("Shimla").status()).isEqualTo(Status.NOT_FOUND);
        assertThat(places.resolveCity("!!!").status()).isEqualTo(Status.NOT_FOUND);
        assertThat(places.knownCity("shimla")).isEmpty();
        assertThat(places.knownCity("BENGALURU")).hasValueSatisfying(c -> assertThat(c.slug()).isEqualTo("bengaluru"));
    }

    @Test
    void theLastGoodCopyKeepsServingWhenListingServiceFails() {
        assertThat(places.resolveCity("bengaluru").status()).isEqualTo(Status.FOUND);

        directoryStatus.set(500);
        now.set(now.get().plus(Duration.ofMinutes(6)));
        assertThat(places.resolveCity("bengaluru").status()).isEqualTo(Status.FOUND);
        assertThat(places.resolveCity("atlantis").status()).isEqualTo(Status.NOT_FOUND);
        int callsAfterFailure = directoryCalls.get();
        // A failed refresh is retried after a short pause, not on every request.
        places.resolveCity("bengaluru");
        assertThat(directoryCalls).hasValue(callsAfterFailure);

        directoryStatus.set(200);
        now.set(now.get().plus(Duration.ofMinutes(1)));
        places.resolveCity("bengaluru");
        assertThat(directoryCalls.get()).isGreaterThan(callsAfterFailure);
        assertThat(places.cachedCity("bengaluru")).isPresent();
    }

    @Test
    void withNothingLoadedAndNothingReachableTheCityIsTakenOnTrust() {
        server.stop(0);
        PlacesClient.CityLookup lookup = places.resolveCity("Pune");
        assertThat(lookup.status()).isEqualTo(Status.UNAVAILABLE);
        assertThat(lookup.city().slug()).isEqualTo("pune");
        assertThat(lookup.city().name()).isEqualTo("Pune");
        assertThat(places.cached()).isEmpty();
    }

    @Test
    void aFailedFirstLoadIsRetriedAndAFreshCopyIsNotFetchedAgain() {
        directoryStatus.set(503);
        places.warmUp();
        assertThat(places.cached()).isEmpty();

        directoryStatus.set(200);
        places.warmUp();
        assertThat(places.cached()).isPresent();
        places.warmUp();
        assertThat(directoryCalls).as("a fresh copy is not fetched again").hasValue(2);
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
