package com.nivas.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.sun.net.httpserver.HttpServer;

/**
 * The edge rate limit against a real Redis (backlog §3.8, BE1-07): the trusted
 * server-side-rendering lane is not held to the per-IP 600/min, a wrong key is,
 * and the key itself never reaches a service.
 *
 * <p>The window is an hour here so a minute boundary in the middle of a test
 * cannot reset the count; the permits are the production defaults.
 */
@RequiresDocker
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = { "nivas.edge.window=1h", "nivas.edge.trusted-key=" + GatewayEdgeLimitIT.KEY,
                "nivas.edge.click-permits-per-client=5", "nivas.edge.click-permits-global=8" })
@Import(Containers.Redis.class)
class GatewayEdgeLimitIT {

    static final String KEY = "edge-limit-it-key-0123456789abcdef0123";
    private static final HttpServer STUB = stub();

    @LocalServerPort
    int port;

    @Autowired
    StringRedisTemplate redis;

    private final HttpClient client = HttpClient.newHttpClient();

    @DynamicPropertySource
    static void serviceUrls(DynamicPropertyRegistry registry) {
        registry.add("NIVAS_SEARCH_URL", () -> "http://localhost:" + STUB.getAddress().getPort());
        registry.add("NIVAS_ANALYTICS_URL", () -> "http://localhost:" + STUB.getAddress().getPort());
    }

    @AfterAll
    static void stop() {
        STUB.stop(0);
    }

    @BeforeEach
    void emptyBuckets() {
        redis.keys("gateway:rl:*").forEach(redis::delete);
    }

    @Test
    void trustedKeyIsNotHeldToThePerIpLimit() throws Exception {
        for (int i = 1; i <= 1_000; i++) {
            HttpResponse<String> response = search(Map.of("X-Nivas-Edge-Key", KEY));
            assertThat(response.statusCode()).as("request %d", i).isEqualTo(200);
            assertThat(response.body()).as("the key reached the service").isEqualTo("key=|trusted=true");
        }
    }

    @Test
    void wrongKeyGetsTheNormalPerIpLimit() throws Exception {
        for (int i = 1; i <= 600; i++) {
            HttpResponse<String> response = search(Map.of("X-Nivas-Edge-Key", "wrong-key"));
            assertThat(response.statusCode()).as("request %d", i).isEqualTo(200);
            assertThat(response.body()).isEqualTo("key=|trusted=");
        }
        HttpResponse<String> limited = search(Map.of("X-Nivas-Edge-Key", "wrong-key"));
        assertThat(limited.statusCode()).isEqualTo(429);
        assertThat(limited.headers().firstValue("Retry-After")).isPresent();
        assertThat(limited.headers().firstValue("X-Robots-Tag")).contains("noindex");
        assertThat(limited.body()).contains("\"type\":\"about:blank\"", "\"status\":429",
                "\"code\":\"rate_limited\"", "\"timestamp\":\"");

        // The trusted lane is a separate bucket: the site keeps rendering.
        assertThat(search(Map.of("X-Nivas-Edge-Key", KEY)).statusCode()).isEqualTo(200);
    }

    /**
     * DEC-88: the website's click intake is trusted with the key but has its own
     * buckets: per visitor address the website forwards, or one small global
     * bucket without one. The web server's own address is never what fills up.
     */
    @Test
    void theClickIntakeHasItsOwnBuckets() throws Exception {
        for (int i = 1; i <= 5; i++) {
            HttpResponse<String> response = click(Map.of("X-Nivas-Edge-Key", KEY, "X-Nivas-Client-Ip", "203.0.113.7"));
            assertThat(response.statusCode()).as("click %d", i).isEqualTo(200);
            assertThat(response.body()).startsWith("key=|trusted=true|xff=203.0.113.7").endsWith("|client=");
        }
        assertThat(click(Map.of("X-Nivas-Edge-Key", KEY, "X-Nivas-Client-Ip", "203.0.113.7")).statusCode())
                .as("the same visitor past its limit").isEqualTo(429);
        assertThat(click(Map.of("X-Nivas-Edge-Key", KEY, "X-Nivas-Client-Ip", "203.0.113.8")).statusCode())
                .as("another visitor").isEqualTo(200);

        // No visitor address: every such click shares one conservative bucket.
        for (int i = 1; i <= 8; i++) {
            assertThat(click(Map.of("X-Nivas-Edge-Key", KEY)).statusCode()).as("anonymous click %d", i)
                    .isEqualTo(200);
        }
        HttpResponse<String> capped = click(Map.of("X-Nivas-Edge-Key", KEY));
        assertThat(capped.statusCode()).isEqualTo(429);
        assertThat(capped.body()).contains("\"code\":\"rate_limited\"");

        // The clicks did not spend the web server's own per-address budget, and a
        // click without the key is an ordinary, untrusted request.
        assertThat(search(Map.of()).statusCode()).isEqualTo(200);
        HttpResponse<String> unkeyed = click(Map.of("X-Nivas-Client-Ip", "203.0.113.9"));
        assertThat(unkeyed.statusCode()).isEqualTo(200);
        assertThat(unkeyed.body()).startsWith("key=|trusted=|xff=").doesNotContain("203.0.113.9");
    }

    private HttpResponse<String> click(Map<String, String> headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + "/api/v1/analytics/promotion-clicks"));
        headers.forEach(builder::header);
        return client.send(builder.POST(HttpRequest.BodyPublishers.ofString("{}")).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> search(Map<String, String> headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/search"));
        headers.forEach(builder::header);
        return client.send(builder.GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Answers {@code key=<X-Nivas-Edge-Key>|trusted=<X-Nivas-Edge-Trusted>}, plus the addresses for clicks. */
    private static HttpServer stub() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/", exchange -> {
                var h = exchange.getRequestHeaders();
                String body = "key=" + value(h.getFirst("X-Nivas-Edge-Key")) + "|trusted="
                        + value(h.getFirst("X-Nivas-Edge-Trusted"));
                if (exchange.getRequestURI().getPath().endsWith("/promotion-clicks")) {
                    body += "|xff=" + value(h.getFirst("X-Forwarded-For")) + "|client="
                            + value(h.getFirst("X-Nivas-Client-Ip"));
                }
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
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

    private static String value(String v) {
        return v == null ? "" : v;
    }
}
