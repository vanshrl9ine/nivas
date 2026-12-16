package com.nivas.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.env.Environment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.sun.net.httpserver.HttpServer;

/**
 * {@code NIVAS_ENV=production}: the client address comes from the load
 * balancer's {@code X-Forwarded-For}, and only when the immediate peer matches
 * {@code NIVAS_LB_CIDR_REGEX}. Here the "balancer" is this test's own loopback
 * address, so the forwarded address is believed; outside production the same
 * header is discarded ({@code GatewayRoutingTest#clientCannotSpoofItsAddress}).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = { "spring.data.redis.port=1", "spring.data.redis.timeout=100ms", "NIVAS_ENV=production",
                "NIVAS_LB_CIDR_REGEX=127[.]0[.]0[.]1|0:0:0:0:0:0:0:1",
                // The production guard refuses localhost origins.
                "NIVAS_ALLOWED_ORIGINS=https://www.nivas.example" })
class GatewayProductionProfileTest {

    private static final HttpServer STUB = stub();

    @LocalServerPort
    int port;

    @Autowired
    Environment environment;

    @DynamicPropertySource
    static void serviceUrls(DynamicPropertyRegistry registry) {
        registry.add("NIVAS_SEARCH_URL", () -> "http://localhost:" + STUB.getAddress().getPort());
    }

    @AfterAll
    static void stop() {
        STUB.stop(0);
    }

    @Test
    void productionProfileTrustsOnlyTheBalancer() throws Exception {
        assertThat(environment.getActiveProfiles()).contains("production");
        assertThat(environment.getProperty("server.forward-headers-strategy")).isEqualTo("native");
        assertThat(environment.getProperty("server.tomcat.remoteip.internal-proxies"))
                .isEqualTo("127[.]0[.]0[.]1|0:0:0:0:0:0:0:1");

        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/search"))
                        .header("X-Forwarded-For", "203.0.113.9").GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body().split(",")[0].trim()).isEqualTo("203.0.113.9");
    }

    /** Echoes the X-Forwarded-For the service received. */
    private static HttpServer stub() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/", exchange -> {
                String forwarded = exchange.getRequestHeaders().getFirst("X-Forwarded-For");
                byte[] bytes = (forwarded == null ? "" : forwarded).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
