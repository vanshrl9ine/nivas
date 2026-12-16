package com.nivas.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.testcontainers.kafka.KafkaContainer;

import com.nimbusds.jwt.SignedJWT;
import com.nivas.contracts.events.Topics;
import com.nivas.security.NivasJwtAuthenticationConverter;
import com.nivas.security.NivasJwtDecoders;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * identity-service end to end with real Postgres, Redis and Kafka, and
 * otp-service replaced by an in-process stub (it is a separate deployable; its
 * own behaviour is covered by {@code OtpFlowIT}).
 *
 * <p>Tokens are checked the way every other service checks them: with a
 * decoder built from this service's published JWK set, over HTTP.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({ Containers.Postgres.class, Containers.Redis.class, Containers.Kafka.class })
@ActiveProfiles("test")
@RequiresDocker
class AuthFlowIT {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String PASSWORD = "correct horse battery staple";

    // ---- otp-service stub --------------------------------------------------------------------

    private record OtpCall(String path, String authorization, JsonNode body) {
    }

    private static final List<OtpCall> OTP_CALLS = new CopyOnWriteArrayList<>();
    private static final String VALID_CODE = "424242";
    /** 202 for normal behaviour; 429 or 500 to simulate otp-service refusing or failing. */
    private static volatile int otpSendStatus = 202;
    private static final HttpServer OTP = otpStub();

    /** The one address on NIVAS_ADMIN_EMAILS, spelled differently from how the account registers it. */
    private static final String ADMIN_EMAIL = "Admin." + UUID.randomUUID().toString().substring(0, 8)
            + "@Example.test";

    @DynamicPropertySource
    static void otpUrl(DynamicPropertyRegistry registry) {
        registry.add("nivas.services.otp", () -> "http://localhost:" + OTP.getAddress().getPort());
        registry.add("nivas.identity.admin.emails", () -> " " + ADMIN_EMAIL.toUpperCase() + " ,other@example.test");
    }

    @AfterAll
    static void stop() {
        OTP.stop(0);
        if (userEvents != null) {
            userEvents.close();
            userEvents = null;
        }
    }

    // ---- fixture -----------------------------------------------------------------------------

    private static KafkaConsumer<String, String> userEvents;

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    KafkaContainer kafka;

    RestClient http;
    JwtDecoder viaJwks;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { })
                .build();
        // Exactly what listing-service et al. are configured with in production.
        viaJwks = NivasJwtDecoders.forJwkSetUri("http://localhost:" + port + "/.well-known/jwks.json", "nivas");
        otpSendStatus = 202;
        OTP_CALLS.clear();
    }

    // ---- password sign-in and the refresh-token lifecycle ------------------------------------

    @Test
    void registerLoginRefreshRotateAndLogout() {
        String email = uniqueEmail();
        ResponseEntity<JsonNode> registered = register(email, PASSWORD, "OWNER");
        assertThat(registered.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        JsonNode user = registered.getBody().get("user");
        assertThat(user.get("email").asString()).isEqualTo(email.toLowerCase());
        assertThat(user.get("role").asString()).isEqualTo("OWNER");
        assertThat(registered.getBody().get("tokenType").asString()).isEqualTo("Bearer");
        assertThat(registered.getBody().get("expiresInSeconds").asLong()).isEqualTo(900);

        // Email matching ignores case.
        ResponseEntity<JsonNode> login = login(email.toUpperCase(), PASSWORD);
        assertThat(login.getStatusCode()).isEqualTo(HttpStatus.OK);
        String access = login.getBody().get("accessToken").asString();
        String refresh = login.getBody().get("refreshToken").asString();

        // The access token reaches a protected endpoint; nothing reaches it without one.
        ResponseEntity<JsonNode> me = me(access);
        assertThat(me.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(me.getBody().get("id").asString()).isEqualTo(user.get("id").asString());
        assertThat(http.get().uri("/api/v1/auth/me").retrieve().toBodilessEntity().getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        // A refresh token is not an access token.
        assertThat(me(refresh).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        // Refresh rotates: a new pair, and the old refresh token is dead.
        ResponseEntity<JsonNode> rotated = refresh(refresh);
        assertThat(rotated.getStatusCode()).isEqualTo(HttpStatus.OK);
        String refresh2 = rotated.getBody().get("refreshToken").asString();
        assertThat(refresh2).isNotEqualTo(refresh);
        assertThat(me(rotated.getBody().get("accessToken").asString()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(refresh(refresh).getStatusCode()).as("reuse of a rotated token")
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        // An access token cannot be used to refresh.
        assertThat(refresh(access).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        // Logout revokes the current refresh token; logging out twice is still fine.
        assertThat(logout(refresh2).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(refresh(refresh2).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(logout(refresh2).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(logout("not-a-jwt").getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
    }

    @Test
    void logoutEverywhereRevokesEverySession() {
        String email = uniqueEmail();
        register(email, PASSWORD, null);
        JsonNode phone = login(email, PASSWORD).getBody();
        JsonNode laptop = login(email, PASSWORD).getBody();

        assertThat(http.post().uri("/api/v1/auth/logout-all")
                .header("Authorization", "Bearer " + phone.get("accessToken").asString())
                .retrieve().toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        assertThat(refresh(phone.get("refreshToken").asString()).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(refresh(laptop.get("refreshToken").asString()).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        // Signing in again afterwards works.
        assertThat(login(email, PASSWORD).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    /**
     * A refresh token is single use even under a race: two tabs (or an attacker
     * and the victim) refreshing at once must not both get a new pair.
     */
    @Test
    void concurrentRefreshesOfOneTokenSucceedOnce() throws Exception {
        String email = uniqueEmail();
        String refresh = register(email, PASSWORD, null).getBody().get("refreshToken").asString();

        List<HttpStatusCode> statuses = inParallel(12, () -> refresh(refresh).getStatusCode());

        assertThat(statuses).filteredOn(HttpStatus.OK::equals).hasSize(1);
        assertThat(statuses).filteredOn(HttpStatus.UNAUTHORIZED::equals).hasSize(11);
    }

    @Test
    void registrationRules() {
        String email = uniqueEmail();
        assertThat(register(email, PASSWORD, null).getStatusCode()).isEqualTo(HttpStatus.CREATED);

        // Duplicate, case-insensitively.
        ResponseEntity<JsonNode> duplicate = register(email.toUpperCase(), PASSWORD, null);
        assertThat(duplicate.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        // Password length: 12 is the minimum.
        assertThat(register(uniqueEmail(), "elevenchars", null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(register(uniqueEmail(), "twelve chars", null).getStatusCode()).isEqualTo(HttpStatus.CREATED);

        // BCrypt reads at most 72 bytes. A longer password must be refused up front,
        // not fail inside the encoder as a 500.
        assertThat(register(uniqueEmail(), "x".repeat(100), null).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(register(uniqueEmail(), "€".repeat(25), null).getStatusCode()).as("25 chars, 75 bytes")
                .isEqualTo(HttpStatus.BAD_REQUEST);
        String longest = "x".repeat(72);
        String atLimit = uniqueEmail();
        assertThat(register(atLimit, longest, null).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(login(atLimit, longest).getStatusCode()).isEqualTo(HttpStatus.OK);

        // Self-registration cannot mint an admin.
        ResponseEntity<JsonNode> admin = register(uniqueEmail(), PASSWORD, "ADMIN");
        assertThat(admin.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(admin.getBody().get("user").get("role").asString()).isEqualTo("SEEKER");

        assertThat(register("not-an-email", PASSWORD, null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void failedLoginsLookTheSameWhetherOrNotTheAccountExists() {
        String email = uniqueEmail();
        register(email, PASSWORD, null);

        ResponseEntity<JsonNode> wrongPassword = login(email, PASSWORD + "!");
        ResponseEntity<JsonNode> noSuchUser = login(uniqueEmail(), PASSWORD);

        assertThat(wrongPassword.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(noSuchUser.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(wrongPassword.getBody().get("detail")).isEqualTo(noSuchUser.getBody().get("detail"));
    }

    // ---- keys and tokens as other services see them ------------------------------------------

    @Test
    void jwksServesTheKeyTokensVerifyWith() throws Exception {
        ResponseEntity<JsonNode> jwks = http.get().uri("/.well-known/jwks.json").retrieve().toEntity(JsonNode.class);
        assertThat(jwks.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(jwks.getHeaders().getCacheControl()).contains("max-age=300").contains("public");
        JsonNode keys = jwks.getBody().get("keys");
        assertThat(keys.size()).isEqualTo(1);
        JsonNode key = keys.get(0);
        assertThat(key.get("kid").asString()).isEqualTo("it-key");
        assertThat(key.get("kty").asString()).isEqualTo("RSA");
        assertThat(key.get("alg").asString()).isEqualTo("RS256");
        assertThat(key.get("use").asString()).isEqualTo("sig");
        // Public half only.
        assertThat(key.has("d")).isFalse();
        assertThat(key.has("p")).isFalse();

        UUID userId;
        String access;
        {
            JsonNode body = register(uniqueEmail(), PASSWORD, "AGENT").getBody();
            userId = UUID.fromString(body.get("user").get("id").asString());
            access = body.get("accessToken").asString();
        }
        assertThat(SignedJWT.parse(access).getHeader().getKeyID()).isEqualTo("it-key");
        assertThat(SignedJWT.parse(access).getHeader().getAlgorithm().getName()).isEqualTo("RS256");

        Jwt jwt = viaJwks.decode(access);
        assertThat(jwt.getSubject()).isEqualTo(userId.toString());
        assertThat(jwt.getClaimAsString("role")).isEqualTo("AGENT");
        assertThat(jwt.getClaimAsString("typ")).isEqualTo("access");
        assertThat(Duration.between(jwt.getIssuedAt(), jwt.getExpiresAt())).isEqualTo(Duration.ofMinutes(15));
    }

    @Test
    void clientCredentialsIssueInternalServiceTokens() {
        ResponseEntity<JsonNode> issued = token("client_credentials", "lead-service", "dev-lead-secret", null);
        assertThat(issued.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(issued.getHeaders().getCacheControl()).contains("no-store");
        JsonNode body = issued.getBody();
        assertThat(body.get("token_type").asString()).isEqualTo("Bearer");
        assertThat(body.get("scope").asString()).isEqualTo("internal");
        assertThat(body.get("expires_in").asLong()).isEqualTo(300);

        Jwt jwt = viaJwks.decode(body.get("access_token").asString());
        assertThat(jwt.getSubject()).isEqualTo("lead-service");
        assertThat(jwt.getClaimAsString("scope")).isEqualTo("internal");
        assertThat(jwt.getClaimAsString("typ")).isEqualTo("service");
        assertThat(jwt.getClaimAsString("role")).isNull();

        // Asking for the one scope explicitly is fine too.
        assertThat(token("client_credentials", "lead-service", "dev-lead-secret", "internal").getStatusCode())
                .isEqualTo(HttpStatus.OK);

        ResponseEntity<JsonNode> badSecret = token("client_credentials", "lead-service", "wrong", null);
        assertThat(badSecret.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(badSecret.getBody().get("error").asString()).isEqualTo("invalid_client");
        // Another client's secret does not work either.
        assertThat(token("client_credentials", "lead-service", "dev-listing-secret", null).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(token("client_credentials", "stranger", "dev-lead-secret", null).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        ResponseEntity<JsonNode> badGrant = token("password", "lead-service", "dev-lead-secret", null);
        assertThat(badGrant.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(badGrant.getBody().get("error").asString()).isEqualTo("unsupported_grant_type");

        ResponseEntity<JsonNode> badScope = token("client_credentials", "lead-service", "dev-lead-secret", "admin");
        assertThat(badScope.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(badScope.getBody().get("error").asString()).isEqualTo("invalid_scope");
    }

    /** A service token proves which service is calling, not which person; it has no "me". */
    @Test
    void serviceTokensCannotActAsAUser() {
        String service = token("client_credentials", "lead-service", "dev-lead-secret", null).getBody()
                .get("access_token").asString();

        assertThat(me(service).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(http.post().uri("/api/v1/auth/logout-all").header("Authorization", "Bearer " + service)
                .retrieve().toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // ---- ADMIN bootstrap (NIVAS_ADMIN_EMAILS) -------------------------------------------------

    @Test
    void aListedAccountBecomesAdminOnceItsEmailIsVerifiedAndIsDemotedWhenNoLongerListed() {
        JsonNode registered = register(ADMIN_EMAIL.toLowerCase(), PASSWORD, "OWNER").getBody();
        String userId = registered.get("user").get("id").asString();
        assertThat(registered.get("user").get("role").asString()).isEqualTo("OWNER");

        // Listed but unverified: anyone can register an address, so that alone grants nothing.
        JsonNode unverified = login(ADMIN_EMAIL, PASSWORD).getBody();
        assertThat(unverified.get("user").get("role").asString()).isEqualTo("OWNER");
        assertThat(viaJwks.decode(unverified.get("accessToken").asString()).getClaimAsString("role"))
                .isEqualTo("OWNER");
        assertThat(adminAudit(userId)).isEmpty();

        // Stand-in for the email verification flow, which arrives with the account work.
        jdbc.update("UPDATE users SET email_verified = true WHERE id = ?::uuid", userId);

        ResponseEntity<JsonNode> promoted = login(ADMIN_EMAIL, PASSWORD);
        assertThat(promoted.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(promoted.getBody().get("user").get("role").asString()).isEqualTo("ADMIN");
        String access = promoted.getBody().get("accessToken").asString();
        Jwt jwt = viaJwks.decode(access);
        assertThat(jwt.getClaimAsString("role")).isEqualTo("ADMIN");
        // What every other service does with the token, so hasRole('ADMIN')
        // (search's POST /api/v1/admin/index/rebuild, for one) lets it through.
        assertThat(new NivasJwtAuthenticationConverter().convert(jwt).getAuthorities())
                .extracting(GrantedAuthority::getAuthority).containsExactly("ROLE_ADMIN");
        assertThat(me(access).getBody().get("role").asString()).isEqualTo("ADMIN");

        assertThat(adminAudit(userId)).singleElement().satisfies(row -> {
            assertThat(row).containsEntry("actor_type", "SYSTEM").containsEntry("actor_user_id", null)
                    .containsEntry("action", "ADMIN_GRANTED").containsEntry("previous_value", "OWNER")
                    .containsEntry("new_value", "ADMIN").containsEntry("reason", "NIVAS_ADMIN_EMAILS");
            assertThat(row.toString()).doesNotContainIgnoringCase(ADMIN_EMAIL);
        });
        assertThat(jdbc.queryForList("""
                SELECT payload::jsonb->'payload'->>'role' FROM outbox_events
                WHERE aggregate_id = ? AND event_type = 'user.updated'""", String.class, userId))
                .containsExactly("ADMIN");

        // Signing in again changes nothing and audits nothing.
        String refresh = login(ADMIN_EMAIL, PASSWORD).getBody().get("refreshToken").asString();
        assertThat(adminAudit(userId)).hasSize(1);

        // The address leaves the list (here: the account's address no longer
        // matches it). The next refresh already carries the old role.
        String moved = "moved." + UUID.randomUUID().toString().substring(0, 8) + "@example.test";
        jdbc.update("UPDATE users SET email = ? WHERE id = ?::uuid", moved, userId);
        ResponseEntity<JsonNode> demoted = refresh(refresh);
        assertThat(demoted.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(demoted.getBody().get("user").get("role").asString()).isEqualTo("OWNER");
        assertThat(viaJwks.decode(demoted.getBody().get("accessToken").asString()).getClaimAsString("role"))
                .isEqualTo("OWNER");
        assertThat(adminAudit(userId)).hasSize(2).last().satisfies(row -> assertThat(row)
                .containsEntry("action", "ADMIN_REVOKED").containsEntry("previous_value", "ADMIN")
                .containsEntry("new_value", "OWNER"));
        assertThat(login(moved, PASSWORD).getBody().get("user").get("role").asString()).isEqualTo("OWNER");
        assertThat(adminAudit(userId)).hasSize(2);
    }

    @Test
    void unlistedAccountsKeepTheirRoleAndNothingIsAudited() {
        String email = uniqueEmail();
        String userId = register(email, PASSWORD, "AGENT").getBody().get("user").get("id").asString();
        jdbc.update("UPDATE users SET email_verified = true WHERE id = ?::uuid", userId);

        JsonNode login = login(email, PASSWORD).getBody();

        assertThat(login.get("user").get("role").asString()).isEqualTo("AGENT");
        assertThat(viaJwks.decode(login.get("accessToken").asString()).getClaimAsString("role")).isEqualTo("AGENT");
        assertThat(adminAudit(userId)).isEmpty();
    }

    // ---- events ------------------------------------------------------------------------------

    @Test
    void registrationIsPublishedThroughTheOutbox() {
        String email = uniqueEmail();
        String userId = register(email, PASSWORD, "OWNER").getBody().get("user").get("id").asString();

        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT topic, event_type, payload::text AS payload FROM outbox_events
                WHERE aggregate_id = ? ORDER BY id""", userId);
        assertThat(rows).singleElement().satisfies(row -> {
            assertThat(row).containsEntry("topic", Topics.USER).containsEntry("event_type", "user.registered");
            // No credential material ever leaves identity-service.
            assertThat((String) row.get("payload")).contains(email.toLowerCase())
                    .doesNotContain("password").doesNotContain("$2a$");
        });

        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(jdbc.queryForObject(
                "SELECT status FROM outbox_events WHERE aggregate_id = ?", String.class, userId))
                .isEqualTo("PUBLISHED"));

        JsonNode event = awaitUserEvent(userId);
        assertThat(event.get("type").asString()).isEqualTo("user.registered");
        assertThat(event.get("producer").asString()).isEqualTo("identity-service");
        JsonNode payload = event.get("payload");
        assertThat(payload.get("userId").asString()).isEqualTo(userId);
        assertThat(payload.get("email").asString()).isEqualTo(email.toLowerCase());
        assertThat(payload.get("role").asString()).isEqualTo("OWNER");
        assertThat(payload.get("enabled").asBoolean()).isTrue();
    }

    // ---- phone sign-in through otp-service ---------------------------------------------------

    @Test
    void phoneSignInCreatesTheAccountOnceAndCallsOtpAsAService() {
        String digits = "9" + String.format("%09d", ThreadLocalRandom.current().nextInt(1_000_000_000));
        String typed = digits.substring(0, 5) + " " + digits.substring(5);
        String normalised = "+91" + digits;

        ResponseEntity<JsonNode> requested = http.post().uri("/api/v1/auth/otp/request")
                .body(Map.of("phone", typed)).retrieve().toEntity(JsonNode.class);
        assertThat(requested.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(requested.getBody().get("phone").asString()).isEqualTo("*********" + digits.substring(6));
        assertThat(requested.getBody().get("resendAfterSeconds").asLong()).isEqualTo(30);

        OtpCall send = OTP_CALLS.getFirst();
        assertThat(send.path()).isEqualTo("/internal/otp/send");
        assertThat(send.body().get("address").asString()).isEqualTo(normalised);
        assertThat(send.body().get("purpose").asString()).isEqualTo("LOGIN");
        // identity-service mints its own service token; otp-service would verify it via the JWK set.
        Jwt caller = viaJwks.decode(send.authorization().substring("Bearer ".length()));
        assertThat(caller.getSubject()).isEqualTo("identity-service");
        assertThat(caller.getClaimAsString("scope")).isEqualTo("internal");

        assertThat(verifyOtp(typed, "000000", null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        ResponseEntity<JsonNode> first = verifyOtp(typed, VALID_CODE, "Ravi Kumar");
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode user = first.getBody().get("user");
        assertThat(user.get("phone").asString()).isEqualTo(normalised);
        assertThat(user.get("phoneVerified").asBoolean()).isTrue();
        assertThat(user.get("fullName").asString()).isEqualTo("Ravi Kumar");
        assertThat(user.get("role").asString()).isEqualTo("SEEKER");
        assertThat(me(first.getBody().get("accessToken").asString()).getStatusCode()).isEqualTo(HttpStatus.OK);

        // Same number, differently spelled: the same account, not a second one.
        ResponseEntity<JsonNode> again = verifyOtp("+91" + digits, VALID_CODE, "Someone Else");
        assertThat(again.getBody().get("user").get("id")).isEqualTo(user.get("id"));
        assertThat(again.getBody().get("user").get("fullName").asString()).isEqualTo("Ravi Kumar");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE aggregate_id = ?", Long.class,
                user.get("id").asString())).isEqualTo(1L);
    }

    @Test
    void otpServiceProblemsSurfaceAsTheRightStatus() {
        String phone = "9" + String.format("%09d", ThreadLocalRandom.current().nextInt(1_000_000_000));

        otpSendStatus = 429;
        ResponseEntity<JsonNode> limited = http.post().uri("/api/v1/auth/otp/request")
                .body(Map.of("phone", phone)).retrieve().toEntity(JsonNode.class);
        assertThat(limited.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(limited.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("42");

        // Fails closed: no code, no sign-in.
        otpSendStatus = 500;
        assertThat(http.post().uri("/api/v1/auth/otp/request").body(Map.of("phone", phone)).retrieve()
                .toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);

        assertThat(http.post().uri("/api/v1/auth/otp/request").body(Map.of("phone", "12ab")).retrieve()
                .toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ---- helpers -----------------------------------------------------------------------------

    private List<Map<String, Object>> adminAudit(String userId) {
        return jdbc.queryForList("""
                SELECT actor_type, actor_user_id, action, previous_value, new_value, reason
                FROM admin_audit WHERE target_user_id = ?::uuid ORDER BY id""", userId);
    }

    private static String uniqueEmail() {
        return "User." + UUID.randomUUID().toString().substring(0, 8) + "@Example.test";
    }

    private ResponseEntity<JsonNode> register(String email, String password, String role) {
        Map<String, Object> body = new java.util.HashMap<>(Map.of(
                "email", email, "password", password, "fullName", "Asha Rao"));
        if (role != null) {
            body.put("role", role);
        }
        return http.post().uri("/api/v1/auth/register").body(body).retrieve().toEntity(JsonNode.class);
    }

    private ResponseEntity<JsonNode> login(String email, String password) {
        return http.post().uri("/api/v1/auth/login").body(Map.of("email", email, "password", password))
                .retrieve().toEntity(JsonNode.class);
    }

    private ResponseEntity<JsonNode> refresh(String refreshToken) {
        return http.post().uri("/api/v1/auth/refresh").body(Map.of("refreshToken", refreshToken))
                .retrieve().toEntity(JsonNode.class);
    }

    private ResponseEntity<Void> logout(String refreshToken) {
        return http.post().uri("/api/v1/auth/logout").body(Map.of("refreshToken", refreshToken))
                .retrieve().toBodilessEntity();
    }

    private ResponseEntity<JsonNode> me(String token) {
        return http.get().uri("/api/v1/auth/me").header("Authorization", "Bearer " + token)
                .retrieve().toEntity(JsonNode.class);
    }

    private ResponseEntity<JsonNode> verifyOtp(String phone, String code, String fullName) {
        Map<String, Object> body = new java.util.HashMap<>(Map.of("phone", phone, "code", code));
        if (fullName != null) {
            body.put("fullName", fullName);
        }
        return http.post().uri("/api/v1/auth/otp/verify").body(body).retrieve().toEntity(JsonNode.class);
    }

    private ResponseEntity<JsonNode> token(String grant, String clientId, String secret, String scope) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", grant);
        form.add("client_id", clientId);
        form.add("client_secret", secret);
        if (scope != null) {
            form.add("scope", scope);
        }
        return http.post().uri("/oauth2/token").contentType(MediaType.APPLICATION_FORM_URLENCODED).body(form)
                .retrieve().toEntity(JsonNode.class);
    }

    private static <T> List<T> inParallel(int n, java.util.concurrent.Callable<T> task) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(n)) {
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return task.call();
                }));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get());
            }
            return results;
        }
    }

    private JsonNode awaitUserEvent(String userId) {
        if (userEvents == null) {
            Properties props = new Properties();
            props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers());
            props.put(ConsumerConfig.GROUP_ID_CONFIG, "auth-flow-it-" + UUID.randomUUID());
            props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
            props.put(ConsumerConfig.METADATA_MAX_AGE_CONFIG, "500");
            props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
            props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
            userEvents = new KafkaConsumer<>(props);
            userEvents.subscribe(List.of(Topics.USER));
        }
        JsonNode[] found = new JsonNode[1];
        await().atMost(TIMEOUT).until(() -> {
            for (ConsumerRecord<String, String> record : userEvents.poll(Duration.ofMillis(200))) {
                if (userId.equals(record.key())) {
                    found[0] = JSON.readTree(record.value());
                }
            }
            return found[0] != null;
        });
        return found[0];
    }

    private static HttpServer otpStub() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/internal/otp/", AuthFlowIT::handleOtp);
            server.start();
            return server;
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static void handleOtp(HttpExchange exchange) throws IOException {
        JsonNode body = JSON.readTree(exchange.getRequestBody().readAllBytes());
        String path = exchange.getRequestURI().getPath();
        OTP_CALLS.add(new OtpCall(path, exchange.getRequestHeaders().getFirst("Authorization"), body));

        int status;
        String response;
        if (path.equals("/internal/otp/send")) {
            status = otpSendStatus;
            response = switch (status) {
                case 202 -> "{\"resendAfterSeconds\":30,\"expiresInSeconds\":600}";
                case 429 -> {
                    exchange.getResponseHeaders().add("Retry-After", "42");
                    yield "{\"title\":\"Too Many Requests\"}";
                }
                default -> "{\"title\":\"boom\"}";
            };
        } else {
            status = 200;
            boolean ok = VALID_CODE.equals(body.path("code").asString());
            response = "{\"verified\":" + ok + ",\"attemptsRemaining\":" + (ok ? 4 : 3) + "}";
        }
        byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
