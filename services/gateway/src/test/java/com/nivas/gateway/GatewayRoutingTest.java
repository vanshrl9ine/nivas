package com.nivas.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.sun.net.httpserver.HttpServer;

/**
 * Routes every documented path to the right service, using one stub HTTP
 * server per service that answers with its own name and echoes the headers
 * that matter.
 *
 * <p>The table is the point. Several paths live inside another service's tree
 * ({@code /properties/{id}/leads} is lead's, {@code /localities/{slug}/reviews}
 * is engagement's), and getting the order wrong sends them to listing-service,
 * which answers 404 — a bug that only shows up as "that page is broken".
 *
 * <p>No Redis here: the edge rate limit fails open, which is also under test.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = { "spring.data.redis.port=1", "spring.data.redis.timeout=100ms",
                "nivas.edge.trusted-key=" + GatewayRoutingTest.EDGE_KEY, "nivas.edge.max-request-size=64KB" })
class GatewayRoutingTest {

    static final String EDGE_KEY = "routing-test-edge-key-0123456789abcdef";

    private static final Map<String, HttpServer> STUBS = new LinkedHashMap<>();

    static {
        for (String name : new String[] { "identity", "listing", "search", "lead", "engagement", "monetization",
                "analytics", "notification" }) {
            STUBS.put(name, stub(name));
        }
    }

    @LocalServerPort
    int port;

    @LocalManagementPort
    int managementPort;

    private final HttpClient client = HttpClient.newHttpClient();

    @DynamicPropertySource
    static void serviceUrls(DynamicPropertyRegistry registry) {
        STUBS.forEach((name, server) -> registry.add("NIVAS_" + name.toUpperCase() + "_URL",
                () -> "http://localhost:" + server.getAddress().getPort()));
    }

    @AfterAll
    static void stop() {
        STUBS.values().forEach(server -> server.stop(0));
    }

    @ParameterizedTest(name = "{0} {1} -> {2}")
    @CsvSource({
            "POST, /api/v1/auth/login, identity",
            "GET,  /.well-known/jwks.json, identity",
            "GET,  /api/v1/properties/11111111-1111-1111-1111-111111111111, listing",
            "POST, /api/v1/properties, listing",
            "GET,  /api/v1/properties/mine, listing",
            "POST, /api/v1/properties/11111111-1111-1111-1111-111111111111/refresh, listing",
            "GET,  /api/v1/localities, listing",
            "GET,  /api/v1/localities/cities, listing",
            "POST, /api/v1/properties/11111111-1111-1111-1111-111111111111/leads, lead",
            "GET,  /api/v1/leads/follow-ups, lead",
            "GET,  /api/v1/me/enquiries, lead",
            "GET,  /api/v1/properties/11111111-1111-1111-1111-111111111111/similar, search",
            "GET,  /api/v1/search, search",
            "GET,  /api/v1/search/suggest, search",
            "POST, /api/v1/assistant/search, search",
            "GET,  /api/v1/home/pune, search",
            "POST, /api/v1/admin/index/rebuild, search",
            "GET,  /api/v1/localities/bengaluru-koramangala/overview, engagement",
            "GET,  /api/v1/localities/bengaluru-koramangala/reviews, engagement",
            "POST, /api/v1/shortlist/11111111-1111-1111-1111-111111111111, engagement",
            "GET,  /api/v1/compare, engagement",
            "GET,  /api/v1/me/recently-viewed, engagement",
            "GET,  /api/v1/saved-searches, engagement",
            "GET,  /api/v1/packages, monetization",
            "GET,  /api/v1/me/entitlements, monetization",
            "POST, /api/v1/checkout, monetization",
            "POST, /api/v1/payments/webhook, monetization",
            "GET,  /api/v1/orders/22222222-2222-2222-2222-222222222222/invoice, monetization",
            "POST, /api/v1/admin/subscriptions/22222222-2222-2222-2222-222222222222/cancel, monetization",
            "GET,  /api/v1/analytics/listings/11111111-1111-1111-1111-111111111111, analytics",
            "GET,  /api/v1/notifications/unread-count, notification",
            // Round 2 (backlog §3.8, tech-design §A6.10), each before the catch-alls.
            "GET,  /api/v1/seo/listings/k7m2x9qa, listing",
            "GET,  /api/v1/seo/listings/resolve, listing",
            "GET,  /api/v1/seo/sitemap/listings, listing",
            "GET,  /api/v1/seo/sitemap/listings/0, listing",
            "GET,  /api/v1/places/cities, listing",
            "GET,  /api/v1/places/resolve, listing",
            "GET,  /api/v1/localities/suggest, listing",
            "GET,  /api/v1/media/config, listing",
            "POST, /api/v1/media/uploads, listing",
            "POST, /api/v1/media/uploads/33333333-3333-3333-3333-333333333333/complete, listing",
            "GET,  /api/v1/admin/moderation/queue, listing",
            "GET,  /api/v1/admin/moderation/audit, listing",
            "POST, /api/v1/admin/listings/11111111-1111-1111-1111-111111111111/takedown, listing",
            "POST, /api/v1/admin/listings/jobs/expiry/run, listing",
            "GET,  /api/v1/admin/listing-reports, listing",
            "POST, /api/v1/properties/11111111-1111-1111-1111-111111111111/views, listing",
            "GET,  /api/v1/properties/11111111-1111-1111-1111-111111111111/viewer, listing",
            "POST, /api/v1/properties/11111111-1111-1111-1111-111111111111/reports, listing",
            "GET,  /api/v1/seo/sitemap/buckets, search",
            "GET,  /api/v1/search/promoted, search",
            "GET,  /api/v1/search/relaxations, search",
            "GET,  /api/v1/search/stats, search",
            "GET,  /api/v1/search/nearby-localities, search",
            "GET,  /api/v1/search/map, search",
            "GET,  /api/v1/home, search",
            "POST, /api/v1/properties/11111111-1111-1111-1111-111111111111/contact-reveal, lead",
            "POST, /api/v1/properties/x/contact-reveal, lead",
            "POST, /api/v1/properties/11111111-1111-1111-1111-111111111111/leads/otp, lead",
            "GET,  /api/v1/leads/counts, lead",
            "POST, /api/v1/admin/users/44444444-4444-4444-4444-444444444444/deactivate, identity",
            "POST, /api/v1/admin/users/44444444-4444-4444-4444-444444444444/seller-type, identity",
            "POST, /api/v1/auth/password/forgot, identity",
            "POST, /api/v1/auth/me/phone/verify, identity",
            "GET,  /api/v1/placements/mine, monetization",
            "POST, /api/v1/placements/55555555-5555-5555-5555-555555555555/move, monetization",
            "GET,  /api/v1/me/billing-details, monetization",
            "PUT,  /api/v1/me/billing-details, monetization",
            "POST, /api/v1/admin/placements/55555555-5555-5555-5555-555555555555/cancel, monetization",
            "POST, /api/v1/admin/billing/jobs/plan-expiry/run, monetization",
            "POST, /api/v1/admin/billing/jobs/order-expiry/run, monetization",
            "GET,  /api/v1/orders/22222222-2222-2222-2222-222222222222/delivery, monetization",
            "POST, /api/v1/admin/alerts/run, engagement",
            "POST, /api/v1/saved-searches/unsubscribe, engagement",
            "GET,  /api/v1/saved-searches/unsubscribe/preview, engagement",
            "POST, /api/v1/analytics/promotion-events, analytics",
            "POST, /api/v1/analytics/promotion-clicks, analytics",
            "POST, /api/v1/analytics/admin/jobs/weekly-digest/run, analytics",
            "GET,  /api/v1/notifications/preferences, notification",
            "POST, /api/v1/notifications/sms/status, notification",
            "POST, /api/v1/notifications/whatsapp/webhook, notification",
    })
    void routes(String method, String path, String expectedService) throws Exception {
        HttpResponse<String> response = send(method, path, Map.of());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).startsWith(expectedService + "|");
    }

    @ParameterizedTest
    @CsvSource({ "/internal/listings/snapshots", "/internal/places", "/oauth2/token", "/actuator/env",
            "/actuator/prometheus", "/actuator/health/readiness", "/actuator/metrics", "/actuator" })
    void internalAndManagementPathsAreNotReachable(String path) throws Exception {
        HttpResponse<String> response = send("GET", path, Map.of());
        assertThat(response.statusCode()).isEqualTo(404);
        assertProblem(response, 404, "not_found");
    }

    /** UAT-122: metrics are not served at the edge, whatever the client asks for (406 was the old answer). */
    @ParameterizedTest
    @CsvSource({ "text/plain", "application/openmetrics-text", "*/*", "application/json" })
    void prometheusIsNotAtTheEdgeForAnyAccept(String accept) throws Exception {
        HttpResponse<String> response = send("GET", "/actuator/prometheus", Map.of("Accept", accept));
        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.body()).doesNotContain("jvm_");
    }

    /** The public port still answers "is it up?", with the status and nothing else. */
    @Test
    void bareHealthStatusIsStillAnsweredOnThePublicPort() throws Exception {
        HttpResponse<String> response = send("GET", "/actuator/health", Map.of());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("{\"status\":\"UP\"}");
        assertThat(response.headers().firstValue("X-Robots-Tag")).contains("noindex");
    }

    /**
     * B1-W1-1: Redis is unreachable here (port 1), so the aggregate on the
     * management port is DOWN, yet the load balancer's check stays 200: a
     * Redis outage must not drain every gateway at once.
     */
    @Test
    void redisDownDoesNotFailTheLoadBalancerCheck() throws Exception {
        HttpResponse<String> aggregate = client.send(HttpRequest.newBuilder(
                URI.create("http://localhost:" + managementPort + "/actuator/health")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(aggregate.statusCode()).isEqualTo(503);
        assertThat(aggregate.body()).contains("DOWN");

        HttpResponse<String> edge = send("GET", "/actuator/health", Map.of());
        assertThat(edge.statusCode()).isEqualTo(200);
        assertThat(edge.body()).isEqualTo("{\"status\":\"UP\"}");
    }

    /** API-13 and qa1 3.8.*: a path no route matches is answered in the full problem+json shape. */
    @Test
    void unmatchedPathsAreProblemJson() throws Exception {
        HttpResponse<String> response = send("GET", "/api/v1/no-such-thing", Map.of());
        assertThat(response.statusCode()).isEqualTo(404);
        assertProblem(response, 404, "not_found");
    }

    /** UAT-123: every response carries noindex: routed, unmatched, blocked and preflight alike. */
    @ParameterizedTest
    @CsvSource({ "GET, /api/v1/search", "GET, /api/v1/no-such-thing", "GET, /internal/places",
            "POST, /api/v1/properties", "GET, /actuator/prometheus" })
    void everyResponseIsNoindex(String method, String path) throws Exception {
        HttpResponse<String> response = send(method, path, Map.of());
        assertThat(response.headers().allValues("X-Robots-Tag")).containsExactly("noindex");
    }

    @Test
    void preflightIsNoindexToo() throws Exception {
        HttpResponse<String> preflight = send("OPTIONS", "/api/v1/search",
                Map.of("Origin", "http://localhost:3000", "Access-Control-Request-Method", "GET"));
        assertThat(preflight.headers().allValues("X-Robots-Tag")).containsExactly("noindex");
    }

    /** §3.8: the right key marks the request trusted downstream, and never reaches a service itself. */
    @Test
    void trustedKeyIsStrippedAndReplacedByTheTrustedMarker() throws Exception {
        String[] echoed = send("GET", "/api/v1/seo/listings/k7m2x9qa", Map.of("X-Nivas-Edge-Key", EDGE_KEY))
                .body().split("\\|", -1);
        assertThat(echoed[5]).as("edge key forwarded").isEmpty();
        assertThat(echoed[6]).as("trusted marker").isEqualTo("true");
    }

    /**
     * B1-W1-2: only reads are trusted. A write through the website's server
     * (or with a leaked key) reaches the service unmarked, so the service keeps
     * its per-IP limit on it; the key is still stripped.
     */
    @Test
    void writesAreNeverTrusted() throws Exception {
        for (String method : new String[] { "POST", "PUT", "PATCH", "DELETE" }) {
            String[] echoed = send(method, "/api/v1/properties/11111111-1111-1111-1111-111111111111/leads",
                    Map.of("X-Nivas-Edge-Key", EDGE_KEY)).body().split("\\|", -1);
            assertThat(echoed[0]).isEqualTo("lead");
            assertThat(echoed[5]).as("%s edge key forwarded", method).isEmpty();
            assertThat(echoed[6]).as("%s trusted marker", method).isEmpty();
        }
        String[] head = send("GET", "/api/v1/search", Map.of("X-Nivas-Edge-Key", EDGE_KEY)).body()
                .split("\\|", -1);
        assertThat(head[6]).isEqualTo("true");
    }

    /**
     * DEC-88: the one listed edge-only write, the promoted-link click, is trusted
     * with the key, so analytics knows the website sent it; the forwarded visitor
     * address becomes its client IP and the header itself is not passed on.
     */
    @Test
    void theClickIntakeIsTheOneTrustedWrite() throws Exception {
        String[] keyed = send("POST", "/api/v1/analytics/promotion-clicks",
                Map.of("X-Nivas-Edge-Key", EDGE_KEY, "X-Nivas-Client-Ip", "203.0.113.7")).body().split("\\|", -1);
        assertThat(keyed[0]).isEqualTo("analytics");
        assertThat(keyed[1].split(",")[0]).as("first X-Forwarded-For entry").isEqualTo("203.0.113.7");
        assertThat(keyed[5]).isEmpty();
        assertThat(keyed[6]).isEqualTo("true");

        String[] withoutKey = send("POST", "/api/v1/analytics/promotion-clicks",
                Map.of("X-Nivas-Client-Ip", "203.0.113.7")).body().split("\\|", -1);
        assertThat(withoutKey[1]).as("a visitor address without the key is ignored").doesNotContain("203.0.113.7");
        assertThat(withoutKey[6]).isEmpty();

        String[] otherAnalyticsWrite = send("POST", "/api/v1/analytics/promotion-events",
                Map.of("X-Nivas-Edge-Key", EDGE_KEY)).body().split("\\|", -1);
        assertThat(otherAnalyticsWrite[6]).isEmpty();
    }

    /** B1-W1-8: doubled slashes, dot segments and path parameters do not get past the block list. */
    @ParameterizedTest
    @CsvSource({ "//internal/places", "/api/../internal/places", "/internal;x=1/places", "/actuator/./prometheus",
            "/api/v1/..//actuator/env" })
    void obfuscatedInternalPathsAreStillBlocked(String path) throws Exception {
        HttpResponse<String> response = send("GET", path, Map.of());
        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.body()).doesNotContain("listing|");
    }

    @Test
    void wrongKeyIsUntrustedAndStillStripped() throws Exception {
        HttpResponse<String> response = send("GET", "/api/v1/search", Map.of("X-Nivas-Edge-Key", "not-the-key"));
        assertThat(response.statusCode()).isEqualTo(200);
        String[] echoed = response.body().split("\\|", -1);
        assertThat(echoed[5]).isEmpty();
        assertThat(echoed[6]).isEmpty();
    }

    @Test
    void clientSentTrustedMarkerIsDropped() throws Exception {
        String[] echoed = send("GET", "/api/v1/search", Map.of("X-Nivas-Edge-Trusted", "true")).body()
                .split("\\|", -1);
        assertThat(echoed[6]).isEmpty();
    }

    private static void assertProblem(HttpResponse<String> response, int status, String code) {
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
                type -> assertThat(type).startsWith("application/problem+json"));
        assertThat(response.body()).contains("\"type\":\"about:blank\"", "\"title\":\"",
                "\"status\":" + status, "\"detail\":\"", "\"code\":\"" + code + "\"", "\"timestamp\":\"");
    }

    /** DEC-115 g: one cap on every request body (64 KB in this test, 10 MB by default). */
    @Test
    void bodiesOverTheCapAreRefused() throws Exception {
        String path = "/api/v1/properties/11111111-1111-1111-1111-111111111111/reports";
        byte[] small = new byte[60 * 1024];
        byte[] large = new byte[200 * 1024];
        java.util.Arrays.fill(small, (byte) 'a');
        java.util.Arrays.fill(large, (byte) 'a');

        HttpResponse<String> fits = client.send(post(path, HttpRequest.BodyPublishers.ofByteArray(small)),
                HttpResponse.BodyHandlers.ofString());
        assertThat(fits.statusCode()).isEqualTo(200);
        assertThat(fits.body()).startsWith("listing|");

        // Declared length over the cap: refused before anything is read.
        HttpResponse<String> declared = client.send(post(path, HttpRequest.BodyPublishers.ofByteArray(large)),
                HttpResponse.BodyHandlers.ofString());
        assertThat(declared.statusCode()).isEqualTo(413);
        assertProblem(declared, 413, "payload_too_large");

        // Chunked, no length: cut off at the cap while it is read.
        HttpResponse<String> chunked = client.send(post(path, HttpRequest.BodyPublishers.ofInputStream(
                () -> new java.io.ByteArrayInputStream(large))), HttpResponse.BodyHandlers.ofString());
        assertThat(chunked.statusCode()).isEqualTo(413);
        assertProblem(chunked, 413, "payload_too_large");
    }

    private HttpRequest post(String path, HttpRequest.BodyPublisher body) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .POST(body).header("Content-Type", "application/json").build();
    }

    /** PM-20: the browser's own viewer id reaches the services, and a cross-origin page may send it. */
    @Test
    void viewerIdIsAllowedAndPassedThrough() throws Exception {
        String viewer = "2f1c6a5e-8f43-4d55-9d3e-0b8d6a3e1f11";
        HttpResponse<String> response = send("GET", "/api/v1/properties/11111111-1111-1111-1111-111111111111",
                Map.of("X-Viewer-Id", viewer));
        assertThat(response.body().split("\\|", -1)[4]).isEqualTo(viewer);

        HttpResponse<String> preflight = send("OPTIONS", "/api/v1/properties/11111111-1111-1111-1111-111111111111",
                Map.of("Origin", "http://localhost:3000", "Access-Control-Request-Method", "GET",
                        "Access-Control-Request-Headers", "x-viewer-id"));
        assertThat(preflight.headers().firstValue("Access-Control-Allow-Headers"))
                .hasValueSatisfying(allowed -> assertThat(allowed.toLowerCase()).contains("x-viewer-id"));
    }

    @Test
    void clientCannotSpoofItsAddress() throws Exception {
        HttpResponse<String> response = send("GET", "/api/v1/search",
                Map.of("X-Forwarded-For", "6.6.6.6", "X-Real-IP", "6.6.6.6"));
        String forwardedFor = response.body().split("\\|", -1)[1];
        assertThat(forwardedFor).doesNotContain("6.6.6.6");
        // First entry is what services use; it must be the address we saw.
        assertThat(forwardedFor.split(",")[0].trim()).isIn("127.0.0.1", "0:0:0:0:0:0:0:1");
    }

    @Test
    void requestIdIsMintedOrKept() throws Exception {
        HttpResponse<String> minted = send("GET", "/api/v1/search", Map.of());
        assertThat(minted.headers().firstValue("X-Request-Id")).isPresent();

        HttpResponse<String> kept = send("GET", "/api/v1/search", Map.of("X-Request-Id", "abc-123"));
        assertThat(kept.headers().firstValue("X-Request-Id")).contains("abc-123");
        assertThat(kept.body().split("\\|", -1)[2]).isEqualTo("abc-123");
    }

    @Test
    void originIsNotForwardedSoServicesDoNotAddSecondCorsHeaders() throws Exception {
        HttpResponse<String> response = send("GET", "/api/v1/search", Map.of("Origin", "http://localhost:3000"));
        assertThat(response.body().split("\\|", -1)[3]).isEmpty();
        assertThat(response.headers().allValues("Access-Control-Allow-Origin")).containsExactly("http://localhost:3000");
    }

    private HttpResponse<String> send(String method, String path, Map<String, String> headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path.trim()))
                .method(method.trim(), method.trim().equals("GET") ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString("{}"))
                .header("Content-Type", "application/json");
        headers.forEach((name, value) -> {
            // The JDK client refuses to set some headers itself; skip those.
            try {
                builder.header(name, value);
            } catch (IllegalArgumentException ignored) {
                // restricted header
            }
        });
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Answers {@code name|x-forwarded-for|x-request-id|origin|x-viewer-id|x-nivas-edge-key|x-nivas-edge-trusted}. */
    private static HttpServer stub(String name) {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/", exchange -> {
                var h = exchange.getRequestHeaders();
                String body = String.join("|", name, value(h.getFirst("X-Forwarded-For")),
                        value(h.getFirst("X-Request-Id")), value(h.getFirst("Origin")),
                        value(h.getFirst("X-Viewer-Id")), value(h.getFirst("X-Nivas-Edge-Key")),
                        value(h.getFirst("X-Nivas-Edge-Trusted")));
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
