package com.nivas.gateway.contract;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.InvocationInterceptor;
import org.junit.jupiter.api.extension.ReflectiveInvocationContext;
import org.opentest4j.TestAbortedException;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.sun.net.httpserver.HttpServer;

/**
 * Launch contract for the gateway's edge behaviour (backlog §3.0.1, §3.8; BE1-07; QA1-E, written red first).
 *
 * <p>Every service is a stub that answers with its name and the headers it received, so the test can see what
 * the edge forwards. Redis is real, so the per-IP flood guard is real. The flood tests run last: they spend the
 * one test IP's budget.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(Containers.Redis.class)
@RequiresDocker
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@ExtendWith(EdgeTrustContractIT.Pending.class)
class EdgeTrustContractIT {

    static final String EDGE_KEY = "dev-only-edge-key-for-contract-tests";
    static final int IP_PERMITS = 100;
    static final Map<String, HttpServer> STUBS = new LinkedHashMap<>();

    static {
        for (String name : new String[] { "identity", "listing", "search", "lead", "engagement", "monetization",
                "analytics", "notification" }) {
            STUBS.put(name, stub(name));
        }
    }

    @DynamicPropertySource
    static void edge(DynamicPropertyRegistry r) {
        STUBS.forEach((name, server) -> r.add("NIVAS_" + name.toUpperCase() + "_URL",
                () -> "http://localhost:" + server.getAddress().getPort()));
        r.add("NIVAS_EDGE_PERMITS", () -> String.valueOf(IP_PERMITS));
        r.add("NIVAS_EDGE_TRUSTED_KEY", () -> EDGE_KEY);
    }

    @AfterAll
    static void stop() {
        STUBS.values().forEach(s -> s.stop(0));
    }

    @LocalServerPort
    int port;

    private final HttpClient client = HttpClient.newHttpClient();

    /** UAT-123: the right key marks the request trusted downstream, and the key itself never leaves the edge. */
    @Test
    @Order(1)
    void rightKeyIsTrustedAndStripped() throws Exception {
        String seen = send("GET", "/api/v1/search", Map.of("X-Nivas-Edge-Key", EDGE_KEY)).body();
        assertThat(header(seen, "x-nivas-edge-trusted")).isEqualTo("true");
        assertThat(seen).doesNotContainIgnoringCase("x-nivas-edge-key").doesNotContain(EDGE_KEY);
    }

    /** A wrong key is simply untrusted: no error, still stripped. */
    @Test
    @Order(2)
    void wrongKeyIsUntrustedAndStripped() throws Exception {
        HttpResponse<String> r = send("GET", "/api/v1/search", Map.of("X-Nivas-Edge-Key", "guess"));
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(header(r.body(), "x-nivas-edge-trusted")).isEmpty();
        assertThat(r.body()).doesNotContainIgnoringCase("x-nivas-edge-key").doesNotContain("guess");
    }

    /** A client cannot claim trust by sending the downstream header itself. */
    @Test
    @Order(3)
    void clientSentTrustHeaderIsStripped() throws Exception {
        String seen = send("GET", "/api/v1/search", Map.of("X-Nivas-Edge-Trusted", "true")).body();
        assertThat(header(seen, "x-nivas-edge-trusted")).isEmpty();
    }

    /** UAT-122: every API response, success or error, carries X-Robots-Tag: noindex. */
    @Test
    @Order(4)
    void everyResponseIsNoindex() throws Exception {
        for (String path : List.of("/api/v1/search", "/api/v1/no-such-thing", "/internal/listings/x")) {
            HttpResponse<String> r = send("GET", path, Map.of());
            assertThat(r.headers().firstValue("X-Robots-Tag")).as(path).hasValue("noindex");
        }
    }

    /** UAT-123: metrics are on the management port only, never at the edge. */
    @Test
    @Order(5)
    void prometheusIsNotAtTheEdge() throws Exception {
        HttpResponse<String> r = send("GET", "/actuator/prometheus", Map.of());
        assertThat(r.statusCode()).isEqualTo(404);
        assertThat(r.body()).doesNotContain("jvm_memory").doesNotContain("http_server_requests");
    }

    /** §3.0.1: internal and management paths stay unreachable from outside, as problem+json. */
    @Test
    @Order(6)
    void internalPathsAreNotReachable() throws Exception {
        for (String path : List.of("/internal/listings/11111111-1111-1111-1111-111111111111/contact",
                "/internal/placements/live", "/internal/notifications/otp", "/oauth2/token", "/actuator/env")) {
            HttpResponse<String> r = send("GET", path, Map.of());
            assertThat(r.statusCode()).as(path).isEqualTo(404);
            assertThat(r.body()).as(path).doesNotStartWith("identity|").doesNotContain("|listing|");
        }
    }

    /** §3.0.1: errors at the edge carry the full problem shape the web relies on. */
    @Test
    @Order(7)
    void edgeErrorsHaveTheFullProblemShape() throws Exception {
        HttpResponse<String> r = send("GET", "/api/v1/no-such-thing", Map.of());
        assertThat(r.statusCode()).isEqualTo(404);
        assertThat(r.headers().firstValue("Content-Type")).hasValueSatisfying(
                t -> assertThat(t).startsWith("application/problem+json"));
        assertThat(r.body()).contains("\"type\"", "\"title\"", "\"status\"", "\"code\":\"not_found\"", "\"timestamp\"");
    }

    /** §3.8: every route added for launch reaches its service (ordered before the catch-alls). */
    @Test
    @Order(8)
    void launchRoutesReachTheirServices() throws Exception {
        String id = "11111111-1111-1111-1111-111111111111";
        Map<String, String> table = new LinkedHashMap<>();
        table.put("GET /api/v1/seo/listings/k7m2x9qa", "listing");
        table.put("GET /api/v1/seo/listings/resolve", "listing");
        table.put("GET /api/v1/seo/sitemap/listings/0", "listing");
        table.put("GET /api/v1/places/cities", "listing");
        table.put("GET /api/v1/media/config", "listing");
        table.put("GET /api/v1/admin/moderation/queue", "listing");
        table.put("POST /api/v1/admin/listings/" + id + "/takedown", "listing");
        table.put("GET /api/v1/admin/listing-reports", "listing");
        table.put("GET /api/v1/seo/sitemap/buckets", "search");
        table.put("GET /api/v1/search/promoted", "search");
        table.put("POST /api/v1/properties/" + id + "/contact-reveal", "lead");
        table.put("POST /api/v1/properties/" + id + "/leads/otp", "lead");
        table.put("GET /api/v1/admin/users/" + id, "identity");
        table.put("GET /api/v1/placements/mine", "monetization");
        table.put("GET /api/v1/me/billing-details", "monetization");
        table.put("POST /api/v1/admin/placements/" + id + "/cancel", "monetization");
        table.put("POST /api/v1/admin/billing/jobs/order-expiry/run", "monetization");
        table.put("POST /api/v1/admin/alerts/run", "engagement");
        table.put("POST /api/v1/analytics/promotion-events", "analytics");
        table.put("POST /api/v1/analytics/promotion-clicks", "analytics");
        table.put("POST /api/v1/notifications/sms/status", "notification");
        List<String> wrong = new ArrayList<>();
        for (var row : table.entrySet()) {
            String[] mp = row.getKey().split(" ", 2);
            HttpResponse<String> r = send(mp[0], mp[1], Map.of());
            if (r.statusCode() != 200 || !r.body().startsWith(row.getValue() + "|")) {
                wrong.add(row.getKey() + " -> " + r.statusCode() + " " + r.body().split("\\|")[0]);
            }
        }
        assertThat(wrong).as("routes that miss their service").isEmpty();
    }

    /**
     * §3.11 / BE2-16: link-click intake is a POST that only the website's own server may make (analytics answers
     * 401 {@code edge_only} unless the gateway marks the request trusted). After B1-W1-2 the gateway marks only
     * reads, so every promoted click from the web's {@code /r/} handler is refused and nothing is counted. Filed as
     * W2-QA1-BE1-2; whichever side carries the fix, the click intake must still learn that the website sent it.
     */
    @Test
    @Order(9)
    void theWebsitesClickIntakeIsMarkedTrusted() throws Exception {
        HttpResponse<String> r = send("POST", "/api/v1/analytics/promotion-clicks",
                Map.of("X-Nivas-Edge-Key", EDGE_KEY));
        assertThat(r.body()).startsWith("analytics|").doesNotContain(EDGE_KEY);
        assertThat(header(r.body(), "x-nivas-edge-trusted")).as("a click sent by the website's server")
                .isEqualTo("true");
    }

    /**
     * Review B1-W1-2: the edge key lifts read limits only. A POST with the key is not marked trusted downstream
     * (the services' write buckets then key on the client address) and is held to the per-IP flood limit, so an
     * anonymous enquiry sent through the web server, or with a leaked key, still gets 429.
     */
    @Test
    @Order(97)
    void trustedKeyDoesNotLiftWriteLimits() throws Exception {
        String enquiry = "/api/v1/properties/11111111-1111-1111-1111-111111111111/leads";
        HttpResponse<String> first = send("POST", enquiry, Map.of("X-Nivas-Edge-Key", EDGE_KEY));
        assertThat(first.body()).startsWith("lead|").doesNotContain(EDGE_KEY);
        assertThat(header(first.body(), "x-nivas-edge-trusted")).as("a write is never edge-trusted").isEmpty();
        HttpResponse<String> last = first;
        for (int i = 0; i < IP_PERMITS + 50 && last.statusCode() != 429; i++) {
            last = send("POST", enquiry, Map.of("X-Nivas-Edge-Key", EDGE_KEY));
        }
        assertThat(last.statusCode()).as("edge-keyed POSTs after the per-IP limit").isEqualTo(429);
    }

    /** BE1-07 acceptance: the trusted SSR key is not held to the per-IP flood limit. */
    @Test
    @Order(98)
    void trustedTrafficIsNotIpLimited() throws Exception {
        int limited = 0;
        for (int i = 0; i < IP_PERMITS + 50; i++) {
            if (send("GET", "/api/v1/search", Map.of("X-Nivas-Edge-Key", EDGE_KEY)).statusCode() == 429) {
                limited++;
            }
        }
        assertThat(limited).as("429s for trusted traffic").isZero();
    }

    /** The flood guard still applies to everyone else (600/min in production; lowered here). */
    @Test
    @Order(99)
    void untrustedTrafficIsIpLimited() throws Exception {
        HttpResponse<String> last = null;
        for (int i = 0; i < IP_PERMITS + 50; i++) {
            last = send("GET", "/api/v1/search", Map.of());
            if (last.statusCode() == 429) {
                break;
            }
        }
        assertThat(last.statusCode()).isEqualTo(429);
        assertThat(last.headers().firstValue("Content-Type")).hasValueSatisfying(
                t -> assertThat(t).startsWith("application/problem+json"));
    }

    // ------------------------------------------------------------------------------------------ helpers

    private HttpResponse<String> send(String method, String path, Map<String, String> headers) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        headers.forEach(b::header);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** The stub echoes "service|name: value|name: value…" with lower-case header names. */
    private static String header(String echoed, String name) {
        for (String part : echoed.split("\\|")) {
            if (part.startsWith(name + ": ")) {
                return part.substring(name.length() + 2);
            }
        }
        return "";
    }

    private static HttpServer stub(String name) {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/", exchange -> {
                StringBuilder body = new StringBuilder(name);
                exchange.getRequestHeaders().forEach((k, v) -> body.append('|').append(k.toLowerCase())
                        .append(": ").append(String.join(",", v)));
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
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
            // DEC-75 (a): a listed test that passes fails the build, strict or not, until its line is deleted
            throw new AssertionError("FIXED " + id + " passes but is listed as waiting on " + ticket
                    + ": delete its line in scripts/contract/it-pending.properties");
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
