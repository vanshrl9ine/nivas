package com.nivas.verify;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.nivas.contracts.events.EventEnvelope;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.events.UserChanged;
import com.nivas.contracts.identity.Role;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.messaging.EventCodec;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;
import com.sun.net.httpserver.HttpServer;

/**
 * F-28 verified enquiries (BE3-13) with {@code NIVAS_LEAD_OTP_REQUIRED=true} on a
 * test stack (the logging SMS stand-in counts as enabled there, T-10), against
 * real Postgres, Kafka and Redis and an otp-service stand-in whose right code is
 * {@value #RIGHT_CODE}.
 */
@RequiresDocker
@SpringBootTest(properties = {
        "spring.config.import=classpath:nivas-test.yml",
        "nivas.lead.verify.required=true" })
@AutoConfigureMockMvc
@Import({ Containers.Postgres.class, Containers.Kafka.class, Containers.Redis.class })
class VerifiedEnquiryIT {

    static final String RIGHT_CODE = "424242";
    static final List<String> SENT = new CopyOnWriteArrayList<>();
    static final AtomicInteger IPS = new AtomicInteger(1);
    /** Accounts identity-service says have a verified phone; everyone else is "no". */
    static final Set<UUID> IDENTITY_VERIFIED = ConcurrentHashMap.newKeySet();
    static final Pattern PHONE_VERIFICATION = Pattern.compile("/internal/users/([0-9a-f-]{36})/phone-verification");
    static final HttpServer STUB = stub();

    @DynamicPropertySource
    static void services(DynamicPropertyRegistry registry) {
        String base = "http://127.0.0.1:" + STUB.getAddress().getPort();
        registry.add("nivas.services.listing", () -> base);
        registry.add("nivas.services.otp", () -> base);
        registry.add("nivas.services.identity", () -> base);
        registry.add("nivas.client.token-uri", () -> base + "/oauth2/token");
    }

    @AfterAll
    static void stop() {
        STUB.stop(0);
    }

    /**
     * otp-service, identity-service's phone check and the token endpoint; listing-service's snapshot endpoint is
     * "unreachable".
     */
    private static HttpServer stub() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                String path = exchange.getRequestURI().getPath();
                String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                int status = 503;
                String json = "{}";
                Matcher phoneCheck = PHONE_VERIFICATION.matcher(path);
                if (phoneCheck.matches()) {
                    status = 200;
                    json = "{\"userId\":\"" + phoneCheck.group(1) + "\",\"phoneVerified\":"
                            + IDENTITY_VERIFIED.contains(UUID.fromString(phoneCheck.group(1))) + "}";
                } else if (path.equals("/oauth2/token")) {
                    status = 200;
                    json = "{\"access_token\":\"" + TestTokens.service("lead-service")
                            + "\",\"token_type\":\"Bearer\",\"expires_in\":3600}";
                } else if (path.equals("/internal/otp/send")) {
                    SENT.add(request);
                    status = 200;
                    json = "{\"resendAfterSeconds\":30,\"expiresInSeconds\":600}";
                } else if (path.equals("/internal/otp/verify")) {
                    status = 200;
                    json = "{\"verified\":" + (request.contains("\"code\":\"" + RIGHT_CODE + "\"")
                            && request.contains("\"purpose\":\"LEAD_CONTACT\"")) + "}";
                }
                byte[] body = json.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    KafkaTemplate<String, String> kafka;

    @Autowired
    EventCodec codec;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void aFirstAnonymousEnquiryNeedsACodeAndTheTokenCoversTheNext() throws Exception {
        UUID ownerId = UUID.randomUUID();
        UUID first = listing(ownerId, "2BHK in Wakad");
        UUID second = listing(ownerId, "3BHK in Aundh");
        String ip = nextIp();

        // No code, no token: refused, nothing written, no budget used.
        mvc.perform(enquiry(first, ip, body("Asha", "+919876500011", "")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("otp_required"));

        // The code is texted as a LEAD_CONTACT code to the normalised number.
        mvc.perform(post("/api/v1/properties/{id}/leads/otp", first).with(remote(ip))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"phone\":\"9876500011\"}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.resendAfterSeconds").value(30));
        assertThat(SENT).anySatisfy(sent -> assertThat(sent)
                .contains("\"purpose\":\"LEAD_CONTACT\"", "\"address\":\"+919876500011\""));

        mvc.perform(enquiry(first, ip, body("Asha", "+919876500011", "\"otpCode\":\"000000\"")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_code"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM leads WHERE listing_id = ?", Long.class, first))
                .isZero();

        String accepted = mvc.perform(enquiry(first, ip,
                        body("Asha", "+919876500011", "\"otpCode\":\"" + RIGHT_CODE + "\"")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.verificationToken").isNotEmpty())
                .andReturn().getResponse().getContentAsString();
        String token = accepted.replaceAll(".*\"verificationToken\"\\s*:\\s*\"([^\"]+)\".*", "$1");

        // The next enquiry, about another home, needs only the token.
        mvc.perform(enquiry(second, ip,
                        body("Asha", "9876500011", "\"verificationToken\":\"" + token + "\"")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.verificationToken").isNotEmpty());
        // The token is for that number only.
        mvc.perform(enquiry(second, ip,
                        body("Bo", "+919876500099", "\"verificationToken\":\"" + token + "\"")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("otp_required"));

        // The seller's CRM shows both as verified; the stored lead says so too.
        mvc.perform(get("/api/v1/leads").header("Authorization",
                        TestTokens.bearer(TestTokens.user(ownerId, Role.OWNER))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(2))
                .andExpect(jsonPath("$.content[0].phoneVerified").value(true))
                .andExpect(jsonPath("$.content[1].phoneVerified").value(true));
        String event = jdbc.queryForObject("""
                SELECT payload::text FROM outbox_events
                 WHERE event_type = ? AND payload -> 'payload' ->> 'listingId' = ?""", String.class,
                EventTypes.LEAD_CREATED, first.toString());
        assertThat(event).contains("\"phoneVerified\": true").doesNotContain(token);
    }

    @Test
    void aSignedInUserWithAVerifiedPhoneIsNeverAsked() throws Exception {
        UUID ownerId = UUID.randomUUID();
        UUID buyerId = UUID.randomUUID();
        UUID listingId = listing(ownerId, "1BHK in Hinjewadi");
        EventEnvelope envelope = codec.envelope(EventTypes.USER_UPDATED, buyerId.toString(), 1,
                new UserChanged(buyerId, null, "Kiran", "+919876500022", true, Role.SEEKER, true, false, null, null,
                        null));
        kafka.send(Topics.USER, buyerId.toString(), codec.write(envelope)).get();
        await().atMost(Duration.ofSeconds(60)).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM user_contacts WHERE user_id = ?", Long.class, buyerId) == 1);

        mvc.perform(enquiry(listingId, nextIp(), body("Kiran", "+919876500022", ""))
                        .header("Authorization", TestTokens.bearer(TestTokens.user(buyerId, Role.SEEKER))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.verificationToken").doesNotExist());

        mvc.perform(get("/api/v1/leads").header("Authorization",
                        TestTokens.bearer(TestTokens.user(ownerId, Role.OWNER))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].phoneVerified").value(true));
    }

    /**
     * RC-BE-CORRECTNESS-3 (DEC-109 b): identity says the account's phone is verified, but lead's copy never catches
     * up. The enquiry is "try again shortly", as a reveal is, not a request for a code; nothing is written or sent.
     */
    @Test
    void aSignedInUserWhoseVerifiedPhoneHasNotReachedLeadIsAskedToTryAgain() throws Exception {
        UUID ownerId = UUID.randomUUID();
        UUID buyerId = UUID.randomUUID();
        UUID listingId = listing(ownerId, "2BHK in Baner");
        EventEnvelope envelope = codec.envelope(EventTypes.USER_UPDATED, buyerId.toString(), 1,
                new UserChanged(buyerId, null, "Meera", "+919876500044", false, Role.SEEKER, true, false, null, null,
                        null));
        kafka.send(Topics.USER, buyerId.toString(), codec.write(envelope)).get();
        await().atMost(Duration.ofSeconds(60)).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM user_contacts WHERE user_id = ?", Long.class, buyerId) == 1);
        IDENTITY_VERIFIED.add(buyerId);

        mvc.perform(enquiry(listingId, nextIp(), body("Meera", "+919876500044", ""))
                        .header("Authorization", TestTokens.bearer(TestTokens.user(buyerId, Role.SEEKER))))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("temporarily_unavailable"));

        assertThat(jdbc.queryForObject("SELECT count(*) FROM leads WHERE listing_id = ?", Long.class, listingId))
                .isZero();
        assertThat(SENT).noneSatisfy(sent -> assertThat(sent).contains("+919876500044"));
    }

    @Test
    void codeRequestsAreLimitedPerNumber() throws Exception {
        UUID listingId = UUID.randomUUID();
        for (int i = 0; i < LeadVerification.CODES_PER_NUMBER; i++) {
            mvc.perform(post("/api/v1/properties/{id}/leads/otp", listingId).with(remote(nextIp()))
                            .contentType(MediaType.APPLICATION_JSON).content("{\"phone\":\"+919876500033\"}"))
                    .andExpect(status().isAccepted());
        }
        mvc.perform(post("/api/v1/properties/{id}/leads/otp", listingId).with(remote(nextIp()))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"phone\":\"+919876500033\"}"))
                .andExpect(status().isTooManyRequests());
    }

    private UUID listing(UUID ownerId, String title) throws Exception {
        UUID id = UUID.randomUUID();
        Instant now = Instant.now();
        ListingSnapshot snapshot = new ListingSnapshot(id, 1, ownerId, PropertyStatus.ACTIVE, title, null, null,
                null, null, null, null, null, List.of(), null, null, null, null, null, null, null, null,
                new BigDecimal("4500000"), null, null, null, null, false, null, null, null, "Pune", "Maharashtra",
                null, null, null, null, null, false, 0, 0, null, 0, null, now, null, now, now);
        EventEnvelope envelope = codec.envelope(EventTypes.LISTING_CHANGED, id.toString(), 1, snapshot);
        kafka.send(Topics.LISTING, id.toString(), codec.write(envelope)).get();
        await().atMost(Duration.ofSeconds(60)).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM listing_ref WHERE id = ?", Long.class, id) == 1);
        return id;
    }

    private static MockHttpServletRequestBuilder enquiry(UUID listingId, String ip, String body) {
        return post("/api/v1/properties/{id}/leads", listingId).with(remote(ip))
                .contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private static String body(String name, String phone, String extra) {
        return "{\"name\":\"%s\",\"email\":\"%s@example.test\",\"phone\":\"%s\"%s}".formatted(name,
                name.toLowerCase(java.util.Locale.ROOT), phone, extra.isEmpty() ? "" : "," + extra);
    }

    /** Each test enquires from its own address so the anonymous per-IP budget is not shared. */
    private static String nextIp() {
        return "10.28.0." + IPS.getAndIncrement();
    }

    private static org.springframework.test.web.servlet.request.RequestPostProcessor remote(String ip) {
        return request -> {
            request.setRemoteAddr(ip);
            return request;
        };
    }
}
