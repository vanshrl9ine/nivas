package com.nivas.contract;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.InvocationInterceptor;
import org.junit.jupiter.api.extension.ReflectiveInvocationContext;
import org.opentest4j.TestAbortedException;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

import com.nivas.contracts.identity.Role;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Launch contract for OTP delivery through notification-service (backlog §3.17.1, BE3-07; QA1-E, written red
 * first).
 *
 * <p>notification-service is an in-process stand-in for {@code POST /internal/notifications/otp} that can accept,
 * refuse with {@code 503 sms_unavailable}, or hang. The rule under test: otp-service stores the code and counts
 * its limits only when the send was accepted, and tells its caller {@code 503 sms_unavailable} otherwise.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({ Containers.Redis.class, Containers.Kafka.class })
@ActiveProfiles("test")
@RequiresDocker
@ExtendWith(OtpInternalContractIT.Pending.class)
class OtpInternalContractIT {

    static final ObjectMapper JSON = new ObjectMapper();
    static final String SERVICE = TestTokens.bearer(TestTokens.service("identity-service"));
    static final Notification NOTIFICATION = Notification.start();

    @DynamicPropertySource
    static void downstream(DynamicPropertyRegistry r) {
        r.add("NIVAS_NOTIFICATION_URL", NOTIFICATION::url);
        r.add("nivas.services.notification", NOTIFICATION::url);
        r.add("nivas.client.token-uri", () -> NOTIFICATION.url() + "/oauth2/token");
    }

    @AfterAll
    static void stop() {
        NOTIFICATION.server.stop(0);
    }

    @LocalServerPort
    int port;

    RestClient http;
    String phone;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { })
                .build();
        phone = "+9198" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        NOTIFICATION.mode = "accept";
    }

    /** §3.0.1: OTP endpoints are service-to-service only. */
    @Test
    void onlyServicesMayCall() {
        Map<String, String> body = Map.of("purpose", "VERIFY_PHONE", "address", phone, "channel", "SMS");
        assertThat(http.post().uri("/internal/otp/send").body(body).retrieve().toBodilessEntity()
                .getStatusCode().value()).isEqualTo(401);
        assertThat(http.post().uri("/internal/otp/send")
                .header("Authorization", TestTokens.bearer(TestTokens.user(UUID.randomUUID(), Role.SEEKER)))
                .body(body).retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(403);
        assertThat(NOTIFICATION.sendsTo(phone)).isEmpty();
    }

    /** UAT-160: an accepted send goes to notification-service, authenticated, with the §3.17.1 body. */
    @Test
    void acceptedSendCallsNotificationAndTheCodeVerifies() {
        ResponseEntity<String> sent = send(phone);
        assertThat(sent.getStatusCode().value()).as(sent.getBody()).isEqualTo(202);
        assertThat(NOTIFICATION.sendsTo(phone)).hasSize(1);
        JsonNode call = NOTIFICATION.sendsTo(phone).get(0);
        assertThat(call.get("purpose").asString()).isEqualTo("VERIFY_PHONE");
        assertThat(call.get("channel").asString()).isEqualTo("SMS");
        assertThat(call.get("code").asString()).matches("[0-9]{6}");
        assertThat(call.get("dedupeKey").asString()).isNotBlank();
        assertThat(call.get("authorization").asString()).startsWith("Bearer ");
        assertThat(sent.getBody()).doesNotContain(call.get("code").asString());

        assertThat(verify(phone, call.get("code").asString()).get("verified").asBoolean()).isTrue();
    }

    /** UAT-161: SMS down → 503 sms_unavailable; nothing stored and no limit spent, so a retry is allowed. */
    @Test
    void smsUnavailableIs503AndSpendsNothing() {
        NOTIFICATION.mode = "unavailable";
        ResponseEntity<String> refused = send(phone);
        assertProblem(refused, 503, "sms_unavailable");
        String lost = NOTIFICATION.sendsTo(phone).get(0).get("code").asString();
        assertThat(verify(phone, lost).get("verified").asBoolean()).as("a code that never left is not stored")
                .isFalse();

        NOTIFICATION.mode = "accept";
        ResponseEntity<String> retry = send(phone);
        assertThat(retry.getStatusCode().value()).as("no cooldown after a failed send: %s", retry.getBody())
                .isEqualTo(202);
    }

    /** §3.17.1: a hanging notification-service is cut off at 6 s and reported as sms_unavailable. */
    @Test
    void slowNotificationTimesOutAs503() {
        NOTIFICATION.mode = "hang";
        long started = System.nanoTime();
        ResponseEntity<String> r = send(phone);
        long tookMs = (System.nanoTime() - started) / 1_000_000;
        assertProblem(r, 503, "sms_unavailable");
        assertThat(tookMs).isBetween(5_000L, 9_000L);
    }

    // ------------------------------------------------------------------------------------------ helpers

    private ResponseEntity<String> send(String address) {
        return http.post().uri("/internal/otp/send").header("Authorization", SERVICE)
                .body(Map.of("purpose", "VERIFY_PHONE", "address", address, "channel", "SMS"))
                .retrieve().toEntity(String.class);
    }

    private JsonNode verify(String address, String code) {
        return http.post().uri("/internal/otp/verify").header("Authorization", SERVICE)
                .body(Map.of("purpose", "VERIFY_PHONE", "address", address, "code", code))
                .retrieve().body(JsonNode.class);
    }

    static void assertProblem(ResponseEntity<String> r, int status, String code) {
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(status);
        assertThat(String.valueOf(r.getHeaders().getContentType())).startsWith("application/problem+json");
        assertThat(JSON.readTree(r.getBody()).path("code").asString("")).as(r.getBody()).isEqualTo(code);
    }

    /** notification-service stand-in: records each OTP request (with its Authorization header). */
    static final class Notification {
        final HttpServer server;
        final List<JsonNode> calls = new CopyOnWriteArrayList<>();
        volatile String mode = "accept";

        private Notification(HttpServer server) {
            this.server = server;
        }

        static Notification start() {
            try {
                HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                s.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
                Notification n = new Notification(s);
                s.createContext("/", n::handle);
                s.start();
                return n;
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        List<JsonNode> sendsTo(String address) {
            return calls.stream().filter(c -> address.equals(c.path("address").asString(""))).toList();
        }

        private void handle(HttpExchange ex) throws IOException {
            String path = ex.getRequestURI().getPath();
            byte[] in = ex.getRequestBody().readAllBytes();
            int status;
            String json;
            if (path.equals("/oauth2/token")) {
                status = 200;
                json = "{\"access_token\":\"" + TestTokens.service("otp-service")
                        + "\",\"token_type\":\"Bearer\",\"expires_in\":3600}";
            } else if (path.equals("/internal/notifications/otp")) {
                var node = (tools.jackson.databind.node.ObjectNode) JSON.readTree(new String(in, StandardCharsets.UTF_8));
                String auth = ex.getRequestHeaders().getFirst("Authorization");
                node.put("authorization", auth == null ? "" : auth);
                calls.add(node);
                switch (mode) {
                    case "unavailable" -> {
                        status = 503;
                        json = "{\"code\":\"sms_unavailable\"}";
                    }
                    case "hang" -> {
                        try {
                            Thread.sleep(12_000);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        status = 202;
                        json = "{}";
                    }
                    default -> {
                        status = 202;
                        json = "{}";
                    }
                }
            } else {
                status = 404;
                json = "{}";
            }
            byte[] out = json.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type",
                    status >= 400 ? "application/problem+json" : "application/json");
            ex.sendResponseHeaders(status, out.length);
            ex.getResponseBody().write(out);
            ex.close();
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
