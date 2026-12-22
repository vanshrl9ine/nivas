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
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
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
    /** What the otp stub answers a WhatsApp code (BE3-20). */
    private static volatile int whatsappSendStatus = 202;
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
        whatsappSendStatus = 202;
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
        // DEC-108 f: a personal read is for this browser only.
        assertThat(me.getHeaders().get(HttpHeaders.CACHE_CONTROL)).containsExactly("private, no-store");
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

    /** BE3-06 (§3.7): ten failures lock the email for the window, the right password included. */
    @Test
    void theEleventhFailedLoginForAnAccountIsRefusedEvenWithTheRightPassword() {
        String email = uniqueEmail();
        register(email, PASSWORD, null);
        for (int i = 0; i < 10; i++) {
            // From different addresses: the per-account limit follows the email.
            assertThat(login(email, PASSWORD + i, randomIp()).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        }
        ResponseEntity<JsonNode> eleventh = login(email.toUpperCase(), PASSWORD + "x", randomIp());
        assertThat(eleventh.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(eleventh.getBody().get("code").asString()).isEqualTo("rate_limited");
        long retryAfter = Long.parseLong(eleventh.getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
        assertThat(retryAfter).isBetween(1L, 15 * 60L);
        ResponseEntity<JsonNode> right = login(email, PASSWORD, randomIp());
        assertThat(right.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(right.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isNotBlank();
        assertThat(right.getBody().has("accessToken")).isFalse();

        // An email nobody registered is limited the same way, so the limit reveals nothing.
        String nobody = uniqueEmail();
        for (int i = 0; i < 10; i++) {
            login(nobody, PASSWORD, randomIp());
        }
        assertThat(login(nobody, PASSWORD, randomIp()).getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

        // Successes never count: another account signs in more than ten times.
        String busy = uniqueEmail();
        register(busy, PASSWORD, null);
        for (int i = 0; i < 12; i++) {
            assertThat(login(busy, PASSWORD, randomIp()).getStatusCode()).isEqualTo(HttpStatus.OK);
        }
    }

    @Test
    void fiftyFailedLoginsFromOneAddressStopItAndTwentyRegistrationsAnHourAreTheLimit() {
        String ip = randomIp();
        for (int i = 0; i < 50; i++) {
            login(uniqueEmail(), PASSWORD, ip);
        }
        String email = uniqueEmail();
        register(email, PASSWORD, null);
        assertThat(login(email, PASSWORD, ip).getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(login(email, PASSWORD, randomIp()).getStatusCode()).isEqualTo(HttpStatus.OK);

        String registering = randomIp();
        for (int i = 0; i < 20; i++) {
            assertThat(register(Map.of("email", uniqueEmail(), "password", PASSWORD, "fullName", "Asha Rao"),
                    registering).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        }
        ResponseEntity<JsonNode> twentyFirst = register(
                Map.of("email", uniqueEmail(), "password", PASSWORD, "fullName", "Asha Rao"), registering);
        assertThat(twentyFirst.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(twentyFirst.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isNotBlank();
    }

    // ---- account page (BE3-16, F-31, F-30) ----------------------------------------------------

    /** UAT-037 / F-31 acceptance 1: a phone-only account adds an email, confirms it, sets a password, signs in. */
    @Test
    void aPhoneOnlyAccountAddsAnEmailSetsAPasswordAndSignsInByEmail() {
        String phone = "+91" + randomMobile();
        JsonNode signedIn = verifyOtp(phone, VALID_CODE, "Meena Iyer").getBody();
        String userId = signedIn.get("user").get("id").asString();
        String access = signedIn.get("accessToken").asString();
        assertThat(signedIn.get("user").get("hasPassword").asBoolean()).isFalse();
        assertThat(signedIn.get("user").get("email").isNull()).isTrue();

        String email = uniqueEmail();
        assertThat(requestEmail(access, email).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        JsonNode link = notifications(userId, "auth.email_verify").getLast();
        assertThat(link.get("address").asString()).isEqualTo(email.toLowerCase());
        assertThat(link.get("channel").asString()).isEqualTo("EMAIL");
        String token = emailLinkToken(userId);
        // Nothing changes until the link is posted, and a GET never posts it.
        assertThat(me(access).getBody().get("email").isNull()).isTrue();
        assertThat(http.get().uri("/api/v1/auth/email/verify?token=" + token).retrieve().toEntity(String.class)
                .getStatusCode().is2xxSuccessful()).isFalse();
        assertThat(me(access).getBody().get("emailVerified").asBoolean()).isFalse();

        ResponseEntity<JsonNode> confirmed = verifyEmail(token);
        assertThat(confirmed.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(confirmed.getBody().get("email").asString()).isEqualTo(email.toLowerCase());
        assertThat(verifyEmail(token).getBody().get("code").asString()).isEqualTo("invalid_token");
        JsonNode me = me(access).getBody();
        assertThat(me.get("email").asString()).isEqualTo(email.toLowerCase());
        assertThat(me.get("emailVerified").asBoolean()).isTrue();
        assertThat(latestUserChanged(userId).get("emailVerified").asBoolean()).isTrue();

        // A code was verified moments ago (the sign-in): that is the re-auth for a first password.
        assertThat(changePassword(access, Map.of("newPassword", "short")).getBody().get("code").asString())
                .isEqualTo("weak_password");
        assertThat(changePassword(access, Map.of("newPassword", PASSWORD)).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        ResponseEntity<JsonNode> byEmail = login(email, PASSWORD);
        assertThat(byEmail.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(byEmail.getBody().get("user").get("id").asString()).isEqualTo(userId);
        assertThat(byEmail.getBody().get("user").get("hasPassword").asBoolean()).isTrue();
        assertThat(notifications(userId, "auth.password_changed")).singleElement().satisfies(notice -> {
            assertThat(notice.get("channel").asString()).isEqualTo("EMAIL");
            assertThat(notice.get("address").asString()).isEqualTo(email.toLowerCase());
        });

        // Another account cannot take the address.
        String other = register(uniqueEmail(), PASSWORD, null).getBody().get("accessToken").asString();
        assertThat(requestEmail(other, email.toUpperCase()).getBody().get("code").asString())
                .isEqualTo("email_in_use");
    }

    /** A password change needs the current password; other sessions end, the caller's own stays. */
    @Test
    void changingThePasswordNeedsTheCurrentOneAndSignsOutOtherSessions() {
        String email = uniqueEmail();
        JsonNode registered = register(email, PASSWORD, null).getBody();
        String userId = registered.get("user").get("id").asString();
        assertThat(notifications(userId, "auth.welcome")).singleElement()
                .satisfies(welcome -> assertThat(welcome.get("channel").asString()).isEqualTo("EMAIL"));
        JsonNode laptop = login(email, PASSWORD).getBody();
        String access = registered.get("accessToken").asString();
        String own = registered.get("refreshToken").asString();

        ResponseEntity<JsonNode> withoutCurrent = changePassword(access, Map.of("newPassword", "a whole new passphrase"));
        assertThat(withoutCurrent.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(withoutCurrent.getBody().get("code").asString()).isEqualTo("reauth_required");
        assertThat(changePassword(access, Map.of("currentPassword", PASSWORD + "?",
                "newPassword", "a whole new passphrase")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        assertThat(changePassword(access, Map.of("currentPassword", PASSWORD,
                "newPassword", "a whole new passphrase", "refreshToken", own)).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(refresh(laptop.get("refreshToken").asString()).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(refresh(own).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(login(email, PASSWORD).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(login(email, "a whole new passphrase").getStatusCode()).isEqualTo(HttpStatus.OK);
        // The address was never confirmed, so the notice goes to the in-app inbox.
        assertThat(notifications(userId, "auth.password_changed")).singleElement()
                .satisfies(notice -> assertThat(notice.get("channel").asString()).isEqualTo("IN_APP"));
    }

    /** F-30: agent fields with a per-state RERA check, carried on UserChanged. */
    @Test
    void anAgentProfileIsCheckedAndPublished() {
        JsonNode registered = register(uniqueEmail(), PASSWORD, "OWNER").getBody();
        String userId = registered.get("user").get("id").asString();
        String access = registered.get("accessToken").asString();

        assertThat(updateProfile(access, Map.of("sellerType", "AGENT", "agentReraState", "Maharashtra",
                "agentReraNumber", "9876543210")).getBody().get("code").asString())
                .isEqualTo("invalid_rera_number");
        // DEC-108 h: the shared contact detector, and the field error carries a code.
        ResponseEntity<JsonNode> withPhone = updateProfile(access, Map.of("agencyName", "Call 98765 43210"));
        assertThat(withPhone.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(withPhone.getBody().get("errors")).singleElement().satisfies(error -> {
            assertThat(error.get("field").asString()).isEqualTo("agencyName");
            assertThat(error.get("code").asString()).isEqualTo("contact_details");
        });
        assertThat(updateProfile(access, Map.of("agencyName", "Mehta Realty, mehta at gmail dot com"))
                .getBody().get("errors").get(0).get("code").asString()).isEqualTo("contact_details");
        // RC-BE-SECURITY-3: digit runs split into groups are refused too.
        for (String agency : List.of("Sharma Realty 987 - 654 - 3210", "1800 123 4567")) {
            assertThat(updateProfile(access, Map.of("agencyName", agency)).getBody().get("errors").get(0)
                    .get("code").asString()).as(agency).isEqualTo("contact_details");
        }
        // A long reference number is not a phone (W3-QA1-BE3-4).
        ResponseEntity<JsonNode> withReference = updateProfile(access,
                Map.of("agencyName", "UAT qa1 Realty 202612170044"));
        assertThat(withReference.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(withReference.getBody().get("agencyName").asString()).isEqualTo("UAT qa1 Realty 202612170044");

        ResponseEntity<JsonNode> updated = updateProfile(access, Map.of("fullName", " Kiran Mehta ",
                "sellerType", "AGENT", "agencyName", "Mehta Realty", "agentReraState", "Maharashtra",
                "agentReraNumber", "a51800012345"));
        assertThat(updated.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(updated.getBody().get("fullName").asString()).isEqualTo("Kiran Mehta");
        assertThat(updated.getBody().get("sellerType").asString()).isEqualTo("AGENT");
        assertThat(updated.getBody().get("role").asString()).isEqualTo("AGENT");
        assertThat(updated.getBody().get("agentReraNumber").asString()).isEqualTo("A51800012345");
        JsonNode event = latestUserChanged(userId);
        assertThat(event.get("agencyName").asString()).isEqualTo("Mehta Realty");
        assertThat(event.get("agentReraNumber").asString()).isEqualTo("A51800012345");
        assertThat(event.get("agentReraState").asString()).isEqualTo("Maharashtra");
        assertThat(event.get("role").asString()).isEqualTo("AGENT");

        // A state without a known format takes the general RERA shape; clearing works with "".
        assertThat(updateProfile(access, Map.of("agentReraState", "Goa", "agentReraNumber", "AGGOA12345"))
                .getBody().get("agentReraNumber").asString()).isEqualTo("AGGOA12345");
        JsonNode cleared = updateProfile(access, Map.of("agencyName", "", "agentReraNumber", "",
                "agentReraState", "")).getBody();
        assertThat(cleared.get("agencyName").isNull()).isTrue();
        assertThat(cleared.get("agentReraNumber").isNull()).isTrue();
    }

    /** Review B3-W0-3: a requested address is not the account's until confirmed, so it grants nothing. */
    @Test
    void aRequestedEmailIsNotTheAccountsUntilConfirmedSoItCannotClaimAnAdminAddress() {
        String original = uniqueEmail();
        JsonNode registered = register(original, PASSWORD, "OWNER").getBody();
        String userId = registered.get("user").get("id").asString();
        String access = registered.get("accessToken").asString();
        assertThat(requestEmail(access, original).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(verifyEmail(emailLinkToken(userId)).getStatusCode()).isEqualTo(HttpStatus.OK);
        String refreshToken = login(original, PASSWORD).getBody().get("refreshToken").asString();

        // A verified account asks to move to a listed admin address nobody has registered.
        String listed = "other@example.test";
        assertThat(requestEmail(access, listed).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        ResponseEntity<JsonNode> refreshed = refresh(refreshToken);
        assertThat(refreshed.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(refreshed.getBody().get("user").get("role").asString()).isEqualTo("OWNER");
        assertThat(refreshed.getBody().get("user").get("email").asString()).isEqualTo(original.toLowerCase());
        assertThat(refreshed.getBody().get("user").get("emailVerified").asBoolean()).isTrue();
        assertThat(adminAudit(userId)).isEmpty();

        // Confirming that exact address swaps it; the old address is told.
        assertThat(verifyEmail(emailLinkToken(userId)).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<JsonNode> after = refresh(refreshed.getBody().get("refreshToken").asString());
        assertThat(after.getBody().get("user").get("email").asString()).isEqualTo(listed);
        assertThat(after.getBody().get("user").get("role").asString()).isEqualTo("ADMIN");
        assertThat(notifications(userId, "auth.contact_changed")).singleElement().satisfies(notice -> {
            assertThat(notice.get("address").asString()).isEqualTo(original.toLowerCase());
            assertThat(notice.get("params").get("field").asString()).isEqualTo("email address");
        });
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
        // No signing key is configured here, so the key is ephemeral and its id is its
        // thumbprint, not the configured "it-key" (DEC-108 g): new on every start.
        assertThat(key.get("kid").asString()).isNotEqualTo("it-key").isEqualTo(
                com.nimbusds.jose.jwk.JWK.parse(key.toString()).computeThumbprint().toString());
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
        assertThat(SignedJWT.parse(access).getHeader().getKeyID()).isEqualTo(key.get("kid").asString());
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

        // The account confirms its own address with the emailed link (BE3-16).
        assertThat(requestEmail(registered.get("accessToken").asString(), ADMIN_EMAIL).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);
        assertThat(verifyEmail(emailLinkToken(userId)).getStatusCode()).isEqualTo(HttpStatus.OK);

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
                WHERE aggregate_id = ? AND event_type = 'user.updated' ORDER BY id""", String.class, userId))
                // The confirmed email (still OWNER), then the promotion.
                .containsExactly("OWNER", "ADMIN");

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
        // The account event, then the welcome email (BE3-16).
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0)).containsEntry("topic", Topics.USER).containsEntry("event_type", "user.registered");
        assertThat(rows.get(1)).containsEntry("topic", Topics.NOTIFICATION)
                .containsEntry("event_type", "notification.requested");
        assertThat((String) rows.get(1).get("payload")).contains("\"template\": \"auth.welcome\"");
        assertThat(rows.get(0).get("payload").toString()).contains(email.toLowerCase());
        // No credential material ever leaves identity-service.
        assertThat(rows).allSatisfy(row -> assertThat((String) row.get("payload"))
                .doesNotContain("password").doesNotContain("$2a$"));

        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(jdbc.queryForList(
                "SELECT status FROM outbox_events WHERE aggregate_id = ?", String.class, userId))
                .containsOnly("PUBLISHED"));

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
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE aggregate_id = ? AND topic = ?",
                Long.class, user.get("id").asString(), Topics.USER)).isEqualTo(1L);
        // One welcome (BE3-16), in-app: the account has no email to send it to.
        assertThat(notifications(user.get("id").asString(), "auth.welcome")).singleElement()
                .satisfies(welcome -> assertThat(welcome.get("channel").asString()).isEqualTo("IN_APP"));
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

    // ---- password reset (BE3-02) -------------------------------------------------------------

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void anEmailedResetLinkWorksOnceRevokesSessionsAndVerifiesTheAddress(CapturedOutput output) {
        String email = uniqueEmail();
        String userId = register(email, PASSWORD, "OWNER").getBody().get("user").get("id").asString();
        String oldRefresh = login(email, PASSWORD).getBody().get("refreshToken").asString();

        ResponseEntity<JsonNode> known = forgot(Map.of("email", email.toUpperCase()), randomIp());
        ResponseEntity<JsonNode> unknown = forgot(Map.of("email", uniqueEmail()), randomIp());
        assertThat(known.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(unknown.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(known.getBody().toString()).isEqualTo("{}").isEqualTo(unknown.getBody().toString());

        JsonNode request = resetRequest(userId);
        assertThat(request.get("template").asString()).isEqualTo("auth.password_reset_email");
        assertThat(request.get("channel").asString()).isEqualTo("EMAIL");
        assertThat(request.get("recipientId").asString()).isEqualTo(userId);
        String token = request.get("params").get("token").asString();
        assertThat(request.get("params").get("url").asString()).isEqualTo("/reset-password?token=" + token);
        assertThat(request.get("params").get("expiresInMinutes").asString()).isEqualTo("30");
        assertThat(jdbc.queryForObject("SELECT secret_hash FROM password_reset_tokens WHERE user_id = ?::uuid",
                String.class, userId)).as("only a hash is stored").doesNotContain(token);

        String newPassword = "a brand new passphrase";
        assertThat(reset(Map.of("token", token, "newPassword", newPassword)).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);

        assertThat(refresh(oldRefresh).getStatusCode()).as("sessions from before the reset")
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(login(email, PASSWORD).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        JsonNode signedIn = login(email, newPassword).getBody();
        assertThat(signedIn.get("user").get("emailVerified").asBoolean())
                .as("reading the reset mail proves the address").isTrue();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = 'user.updated'
                  AND (payload -> 'payload' ->> 'emailVerified')::boolean""", Long.class, userId)).isEqualTo(1L);

        ResponseEntity<JsonNode> again = reset(Map.of("token", token, "newPassword", "yet another passphrase"));
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(again.getBody().get("code").asString()).isEqualTo("invalid_token");

        assertThat(output.getAll()).as("the link token is never logged").doesNotContain(token);
    }

    @Test
    void aResetLinkExpiresAfterThirtyMinutesAndOnlyTheNewestWorks() {
        String email = uniqueEmail();
        String userId = register(email, PASSWORD, null).getBody().get("user").get("id").asString();

        forgot(Map.of("email", email), randomIp());
        String first = resetRequest(userId).get("params").get("token").asString();
        Long minutes = jdbc.queryForObject("""
                SELECT round(extract(epoch FROM expires_at - created_at) / 60) FROM password_reset_tokens
                WHERE user_id = ?::uuid""", Long.class, userId);
        assertThat(minutes).isEqualTo(30L);

        forgot(Map.of("email", email), randomIp());
        String second = latestResetRequest(userId).get("params").get("token").asString();
        assertThat(second).isNotEqualTo(first);
        assertThat(reset(Map.of("token", first, "newPassword", "replaced link passphrase")).getBody()
                .get("code").asString()).as("superseded by the newer request").isEqualTo("invalid_token");

        jdbc.update("UPDATE password_reset_tokens SET expires_at = now() - interval '1 second' WHERE user_id = ?::uuid",
                userId);
        assertThat(reset(Map.of("token", second, "newPassword", "expired link passphrase")).getBody()
                .get("code").asString()).isEqualTo("invalid_token");
        assertThat(login(email, PASSWORD).getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<JsonNode> weak = reset(Map.of("token", second, "newPassword", "short"));
        assertThat(weak.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(weak.getBody().get("code").asString()).isEqualTo("validation_failed");
        assertThat(weak.getBody().get("errors").get(0).get("field").asString()).isEqualTo("newPassword");

        ResponseEntity<JsonNode> both = forgot(Map.of("email", email, "phone", "9876543210"), randomIp());
        assertThat(both.getBody().get("code").asString()).isEqualTo("validation_failed");
    }

    @Test
    void knownAndUnknownAddressesTakeTheSameTime() {
        String email = uniqueEmail();
        register(email, PASSWORD, null);
        // Warm both paths (JIT, connection pool, prepared statements) before timing.
        for (int i = 0; i < 3; i++) {
            forgot(Map.of("email", uniqueEmail()), randomIp());
        }
        forgot(Map.of("email", email), randomIp());

        List<Long> known = new ArrayList<>();
        List<Long> unknown = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            known.add(timed(() -> forgot(Map.of("email", email), randomIp())));
            unknown.add(timed(() -> forgot(Map.of("email", uniqueEmail()), randomIp())));
        }
        long gap = Math.abs(median(known) - median(unknown));
        assertThat(gap).as("median known %s ms vs unknown %s ms", known, unknown).isLessThan(50);
    }

    @Test
    void aTextedResetCodeDiesAfterFiveWrongGuesses() {
        String digits = randomMobile();
        String userId = verifyOtp(digits, VALID_CODE, "Phone Person").getBody().get("user").get("id").asString();

        assertThat(forgot(Map.of("phone", digits), randomIp()).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        JsonNode request = resetRequest(userId);
        assertThat(request.get("template").asString()).isEqualTo("auth.password_reset_sms");
        assertThat(request.get("channel").asString()).isEqualTo("SMS");
        assertThat(request.get("address").asString()).isEqualTo("+91" + digits);
        String code = request.get("params").get("code").asString();
        String wrong = code.equals("000000") ? "111111" : "000000";

        for (int i = 0; i < 5; i++) {
            ResponseEntity<JsonNode> miss = reset(Map.of("phone", digits, "code", wrong,
                    "newPassword", "guessing passphrase"));
            assertThat(miss.getBody().get("code").asString()).isEqualTo("invalid_token");
        }
        assertThat(reset(Map.of("phone", digits, "code", code, "newPassword", "too late passphrase"))
                .getStatusCode()).as("locked out after five wrong codes").isEqualTo(HttpStatus.BAD_REQUEST);

        forgot(Map.of("phone", "+91 " + digits), randomIp());
        String fresh = latestResetRequest(userId).get("params").get("code").asString();
        assertThat(reset(Map.of("phone", digits, "code", fresh, "newPassword", "texted code passphrase"))
                .getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(jdbc.queryForObject("SELECT password_hash IS NOT NULL FROM users WHERE id = ?::uuid",
                Boolean.class, userId)).isTrue();

        // An unknown number answers like a known one, and its "code" never works.
        assertThat(forgot(Map.of("phone", randomMobile()), randomIp()).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);
        assertThat(reset(Map.of("phone", randomMobile(), "code", "123456", "newPassword", "nobody passphrase"))
                .getBody().get("code").asString()).isEqualTo("invalid_token");
    }

    @Test
    void forgotPasswordIsLimitedPerAddressAndPerIp() {
        String email = uniqueEmail();
        for (int i = 0; i < 5; i++) {
            assertThat(forgot(Map.of("email", email), randomIp()).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        }
        ResponseEntity<JsonNode> sixth = forgot(Map.of("email", email.toUpperCase()), randomIp());
        assertThat(sixth.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(sixth.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isNotBlank();

        String ip = randomIp();
        for (int i = 0; i < 5; i++) {
            forgot(Map.of("email", uniqueEmail()), ip);
        }
        assertThat(forgot(Map.of("email", uniqueEmail()), ip).getStatusCode())
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

    // ---- phone verification for signed-in accounts (BE3-02) ----------------------------------

    @Test
    void aSignedInAccountVerifiesItsPhoneAndOtherServicesHearOfIt() {
        String email = uniqueEmail();
        JsonNode registered = register(email, PASSWORD, "OWNER").getBody();
        String userId = registered.get("user").get("id").asString();
        String access = registered.get("accessToken").asString();
        String digits = randomMobile();

        assertThat(phoneRequest(access, digits).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        OtpCall send = OTP_CALLS.getFirst();
        assertThat(send.path()).isEqualTo("/internal/otp/send");
        assertThat(send.body().get("purpose").asString()).isEqualTo("VERIFY_PHONE");
        assertThat(send.body().get("address").asString()).isEqualTo("+91" + digits);

        ResponseEntity<JsonNode> wrong = phoneVerify(access, digits, "000000");
        assertThat(wrong.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(wrong.getBody().get("code").asString()).isEqualTo("invalid_code");

        ResponseEntity<JsonNode> verified = phoneVerify(access, digits, VALID_CODE);
        assertThat(verified.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(verified.getBody().get("phone").asString()).isEqualTo("+91" + digits);
        assertThat(verified.getBody().get("phoneVerified").asBoolean()).isTrue();
        assertThat(OTP_CALLS.getLast().body().get("purpose").asString()).isEqualTo("VERIFY_PHONE");
        assertThat(me(access).getBody().get("phoneVerified").asBoolean()).isTrue();

        // Listing and lead keep seller replicas from nivas.user.v1: the change goes out as user.updated.
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = 'user.updated'
                  AND status = 'PUBLISHED' AND (payload -> 'payload' ->> 'phoneVerified')::boolean""",
                Long.class, userId)).isEqualTo(1L));

        // The number now signs this same account in by phone.
        assertThat(verifyOtp(digits, VALID_CODE, null).getBody().get("user").get("id").asString())
                .isEqualTo(userId);

        // Nobody else can claim it.
        String other = register(uniqueEmail(), PASSWORD, null).getBody().get("accessToken").asString();
        int callsBefore = OTP_CALLS.size();
        ResponseEntity<JsonNode> taken = phoneRequest(other, "+91 " + digits);
        // B3-W1-3: the request step answers 202 whether or not the number is taken.
        assertThat(taken.getStatusCode()).isEqualTo(phoneRequest(other, randomMobile()).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);
        assertThat(OTP_CALLS).as("no code is spent on a taken number").hasSize(callsBefore + 1);
        assertThat(OTP_CALLS.getLast().body().get("address").asString()).doesNotEndWith(digits);
        assertThat(phoneVerify(other, digits, VALID_CODE).getBody().get("code").asString())
                .isEqualTo("phone_in_use");

        // Anonymous callers and service tokens are not a person.
        assertThat(http.post().uri("/api/v1/auth/me/phone/request").body(Map.of("phone", digits)).retrieve()
                .toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        String service = token("client_credentials", "lead-service", "dev-lead-secret", null).getBody()
                .get("access_token").asString();
        assertThat(phoneRequest(service, digits).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void phoneCodesThatCannotBeSentAreReportedAsSmsUnavailable() {
        String access = register(uniqueEmail(), PASSWORD, null).getBody().get("accessToken").asString();
        otpSendStatus = 503;
        ResponseEntity<JsonNode> refused = phoneRequest(access, randomMobile());
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(refused.getBody().get("code").asString()).isEqualTo("sms_unavailable");

        ResponseEntity<JsonNode> signIn = http.post().uri("/api/v1/auth/otp/request")
                .body(Map.of("phone", randomMobile())).retrieve().toEntity(JsonNode.class);
        assertThat(signIn.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(signIn.getBody().get("code").asString()).isEqualTo("sms_unavailable");
    }

    /** BE3-20: a code on WhatsApp is asked for by name, and refused as channel_unavailable while it is off. */
    @Test
    void aWhatsAppCodeIsPassedOnAndRefusedAsChannelUnavailableWhileWhatsAppIsOff() {
        String digits = randomMobile();
        ResponseEntity<JsonNode> sent = http.post().uri("/api/v1/auth/otp/request").header("X-Forwarded-For", randomIp())
                .body(Map.of("phone", digits, "channel", "whatsapp")).retrieve().toEntity(JsonNode.class);
        assertThat(sent.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(OTP_CALLS.getLast().body().get("channel").asString()).isEqualTo("WHATSAPP");

        whatsappSendStatus = 400;
        ResponseEntity<JsonNode> refused = http.post().uri("/api/v1/auth/otp/request").header("X-Forwarded-For", randomIp())
                .body(Map.of("phone", randomMobile(), "channel", "WHATSAPP")).retrieve().toEntity(JsonNode.class);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(refused.getBody().get("code").asString()).isEqualTo("channel_unavailable");

        int calls = OTP_CALLS.size();
        ResponseEntity<JsonNode> unknown = http.post().uri("/api/v1/auth/otp/request").header("X-Forwarded-For", randomIp())
                .body(Map.of("phone", randomMobile(), "channel", "FAX")).retrieve().toEntity(JsonNode.class);
        assertThat(unknown.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(OTP_CALLS).hasSize(calls);
    }

    /**
     * Review B3-W3-2: WhatsApp refusals (WhatsApp off) are answers, not failures, and a WhatsApp
     * outage has its own breaker: neither stops SMS sign-in.
     */
    @Test
    void whatsAppRefusalsAndOutagesLeaveSmsSignInWorking() {
        whatsappSendStatus = 400;
        for (int i = 0; i < 25; i++) {
            assertThat(otpRequest(randomMobile(), "WHATSAPP").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        }
        String first = randomMobile();
        assertThat(otpRequest(first, "SMS").getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(verifyOtp(first, VALID_CODE, "Kavya").getStatusCode()).isEqualTo(HttpStatus.OK);

        whatsappSendStatus = 503;
        for (int i = 0; i < 25; i++) {
            ResponseEntity<JsonNode> down = otpRequest(randomMobile(), "WHATSAPP");
            assertThat(down.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(down.getBody().get("code").asString()).isEqualTo("sms_unavailable");
        }
        assertThat(otpRequest(randomMobile(), "SMS").getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
    }

    private ResponseEntity<JsonNode> otpRequest(String phone, String channel) {
        return http.post().uri("/api/v1/auth/otp/request").header("X-Forwarded-For", randomIp())
                .body(Map.of("phone", phone, "channel", channel)).retrieve().toEntity(JsonNode.class);
    }

    // ---- deleting and deactivating accounts (BE3-04) ------------------------------------------

    @Test
    void deletingAnAccountNeedsReauthAndLeavesNothingToSignInWith() {
        String email = uniqueEmail();
        String digits = randomMobile();
        JsonNode registered = register(email, PASSWORD, "OWNER").getBody();
        String userId = registered.get("user").get("id").asString();
        String access = registered.get("accessToken").asString();
        String refreshToken = registered.get("refreshToken").asString();
        phoneRequest(access, digits);
        assertThat(phoneVerify(access, digits, VALID_CODE).getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<JsonNode> noReauth = deleteMe(access, Map.of("confirm", "DELETE"));
        assertThat(noReauth.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(noReauth.getBody().get("code").asString()).isEqualTo("reauth_required");
        ResponseEntity<JsonNode> wrong = deleteMe(access, Map.of("confirm", "DELETE",
                "currentPassword", "not my password at all"));
        assertThat(wrong.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(wrong.getBody().get("code").asString()).isEqualTo("reauth_required");
        ResponseEntity<JsonNode> unconfirmed = deleteMe(access, Map.of("confirm", "yes", "currentPassword", PASSWORD));
        assertThat(unconfirmed.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(me(access).getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(deleteMe(access, Map.of("confirm", "DELETE", "currentPassword", PASSWORD)).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);

        assertThat(login(email, PASSWORD).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(me(access).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(refresh(refreshToken).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        Map<String, Object> row = jdbc.queryForMap("""
                SELECT email, phone, phone_verified, password_hash, full_name, enabled, deleted_at IS NOT NULL AS deleted
                FROM users WHERE id = ?::uuid""", userId);
        assertThat(row).containsEntry("email", null).containsEntry("phone", null)
                .containsEntry("phone_verified", false).containsEntry("password_hash", null)
                .containsEntry("full_name", "Deleted user").containsEntry("enabled", false)
                .containsEntry("deleted", true);
        assertThat(adminAudit(userId)).singleElement().satisfies(audit -> assertThat(audit)
                .containsEntry("actor_type", "SYSTEM").containsEntry("action", "ACCOUNT_DELETED")
                .containsEntry("new_value", "DELETED").containsEntry("reason", "OWNER_REQUEST"));

        // Other services hear enabled=false, with nothing left to reach the person by.
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(jdbc.queryForList("""
                SELECT payload::text FROM outbox_events WHERE aggregate_id = ? AND event_type = 'user.updated'
                  AND status = 'PUBLISHED' AND (payload -> 'payload' ->> 'enabled')::boolean = false""",
                String.class, userId)).singleElement().satisfies(payload -> assertThat(payload)
                        .doesNotContainIgnoringCase(email).doesNotContain(digits)
                        .contains("\"email\": null", "\"phone\": null", "\"deleted\": true")));

        // The address and number are free again: a new account, not the old one.
        JsonNode again = register(email, PASSWORD, null).getBody();
        assertThat(again.get("user").get("id").asString()).isNotEqualTo(userId);
        assertThat(verifyOtp(digits, VALID_CODE, null).getBody().get("user").get("id").asString())
                .isNotEqualTo(userId);
    }

    @Test
    void aPhoneOnlyAccountDeletesWithACodeVerifiedMinutesAgo() {
        String digits = randomMobile();
        JsonNode signedIn = verifyOtp(digits, VALID_CODE, "Ravi").getBody();
        String userId = signedIn.get("user").get("id").asString();

        assertThat(deleteMe(signedIn.get("accessToken").asString(), Map.of("confirm", "DELETE")).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(jdbc.queryForObject("SELECT enabled FROM users WHERE id = ?::uuid", Boolean.class, userId))
                .isFalse();

        // Signing in by phone again makes a fresh account: the old one kept no number.
        assertThat(verifyOtp(digits, VALID_CODE, null).getBody().get("user").get("id").asString())
                .isNotEqualTo(userId);
    }

    @Test
    void republishingSendsEveryAccountAgainForTheReplicas() {
        String adminEmail = uniqueEmail();
        String adminId = register(adminEmail, PASSWORD, null).getBody().get("user").get("id").asString();
        jdbc.update("UPDATE users SET role = 'ADMIN' WHERE id = ?::uuid", adminId);
        String admin = login(adminEmail, PASSWORD).getBody().get("accessToken").asString();
        JsonNode seller = register(uniqueEmail(), PASSWORD, "OWNER").getBody();
        String sellerId = seller.get("user").get("id").asString();
        long before = userEvents(sellerId);
        JsonNode leaver = register(uniqueEmail(), PASSWORD, null).getBody();
        String leaverId = leaver.get("user").get("id").asString();
        assertThat(deleteMe(leaver.get("accessToken").asString(), Map.of("confirm", "DELETE",
                "currentPassword", PASSWORD)).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        long leaverBefore = userEvents(leaverId);

        String service = token("client_credentials", "lead-service", "dev-lead-secret", null).getBody()
                .get("access_token").asString();
        ResponseEntity<JsonNode> internal = http.post().uri("/internal/users/republish")
                .header("Authorization", "Bearer " + service).retrieve().toEntity(JsonNode.class);
        assertThat(internal.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(internal.getBody().get("published").asInt()).isGreaterThanOrEqualTo(2);
        assertThat(userEvents(sellerId)).isEqualTo(before + 1);
        assertThat(jdbc.queryForObject("""
                SELECT payload -> 'payload' ->> 'email' FROM outbox_events
                WHERE aggregate_id = ? AND event_type = 'user.updated' ORDER BY id DESC LIMIT 1""",
                String.class, sellerId)).isNotNull();
        // Accounts deleted before the event said so are cleaned up elsewhere by this.
        assertThat(userEvents(leaverId)).isEqualTo(leaverBefore + 1);
        assertThat(latestUserChanged(leaverId).get("deleted").asBoolean()).isTrue();
        assertThat(latestUserChanged(sellerId).get("deleted").asBoolean()).isFalse();

        ResponseEntity<JsonNode> byAdmin = http.post().uri("/api/v1/admin/users/republish")
                .header("Authorization", "Bearer " + admin).retrieve().toEntity(JsonNode.class);
        assertThat(byAdmin.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(userEvents(sellerId)).isEqualTo(before + 2);

        // A person's token reaches neither the internal route nor, unless ADMIN, the admin one.
        String sellerAccess = seller.get("accessToken").asString();
        assertThat(http.post().uri("/internal/users/republish").header("Authorization", "Bearer " + sellerAccess)
                .retrieve().toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(http.post().uri("/api/v1/admin/users/republish").header("Authorization", "Bearer " + sellerAccess)
                .retrieve().toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(userEvents(sellerId)).isEqualTo(before + 2);
    }

    /** DEC-108 b (W3-QA1-BE1-1, W3-QA1-BE3-3): listing and lead ask when their replica says unverified. */
    @Test
    void listingAndLeadReadWhetherAPhoneIsVerifiedNowAndNoOneElseDoes() {
        JsonNode registered = register(uniqueEmail(), PASSWORD, "OWNER").getBody();
        String userId = registered.get("user").get("id").asString();
        String access = registered.get("accessToken").asString();
        String digits = randomMobile();
        String lead = serviceToken("lead-service", "dev-lead-secret");
        String listing = serviceToken("listing-service", "dev-listing-secret");

        ResponseEntity<JsonNode> before = phoneVerification(userId, lead);
        assertThat(before.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(before.getHeaders().getCacheControl()).contains("no-store").contains("private");
        assertThat(before.getBody().get("userId").asString()).isEqualTo(userId);
        assertThat(before.getBody().get("phoneVerified").asBoolean()).isFalse();

        phoneRequest(access, digits);
        assertThat(phoneVerify(access, digits, VALID_CODE).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<JsonNode> after = phoneVerification(userId, listing);
        assertThat(after.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(after.getBody().get("phoneVerified").asBoolean()).isTrue();
        // Only the answer: no number, no other personal data.
        assertThat(after.getBody().propertyNames()).containsExactlyInAnyOrder("userId", "phoneVerified");
        assertThat(after.getBody().toString()).doesNotContain(digits);

        ResponseEntity<JsonNode> unknown = phoneVerification(UUID.randomUUID().toString(), lead);
        assertThat(unknown.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(unknown.getBody().get("code").asString()).isEqualTo("user_not_found");

        // Another service's token, a person's token (even for their own account) and no token are refused.
        assertThat(phoneVerification(userId, serviceToken("search-service", "dev-search-secret")).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(phoneVerification(userId, access).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(http.get().uri("/internal/users/{id}/phone-verification", userId).retrieve().toBodilessEntity()
                .getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    private String serviceToken(String clientId, String secret) {
        return token("client_credentials", clientId, secret, null).getBody().get("access_token").asString();
    }

    private ResponseEntity<JsonNode> phoneVerification(String userId, String bearer) {
        return http.get().uri("/internal/users/{id}/phone-verification", userId)
                .header("Authorization", "Bearer " + bearer).retrieve().toEntity(JsonNode.class);
    }

    private long userEvents(String userId) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = 'user.updated'",
                Long.class, userId);
    }

    @Test
    void anAdminDeactivatesAnAccountAndItIsAudited() {
        String adminEmail = uniqueEmail();
        String adminId = register(adminEmail, PASSWORD, null).getBody().get("user").get("id").asString();
        jdbc.update("UPDATE users SET role = 'ADMIN' WHERE id = ?::uuid", adminId);
        String admin = login(adminEmail, PASSWORD).getBody().get("accessToken").asString();

        String email = uniqueEmail();
        JsonNode seller = register(email, PASSWORD, "AGENT").getBody();
        String sellerId = seller.get("user").get("id").asString();
        String sellerAccess = seller.get("accessToken").asString();

        // Not an admin: refused, and nothing changes.
        assertThat(deactivate(sellerAccess, adminId).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(http.post().uri("/api/v1/admin/users/{id}/deactivate", sellerId).retrieve().toBodilessEntity()
                .getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(adminAudit(adminId)).isEmpty();

        assertThat(deactivate(admin, UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        ResponseEntity<JsonNode> self = deactivate(admin, adminId);
        assertThat(self.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(self.getBody().get("code").asString()).isEqualTo("cannot_change_self");

        assertThat(http.post().uri("/api/v1/admin/users/{id}/deactivate", sellerId)
                .header("Authorization", "Bearer " + admin).body(Map.of("reason", "Fake listings"))
                .retrieve().toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        // Again: already done, nothing more is audited.
        assertThat(deactivate(admin, sellerId).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        assertThat(adminAudit(sellerId)).singleElement().satisfies(row -> assertThat(row)
                .containsEntry("actor_type", "ADMIN").containsEntry("actor_user_id", UUID.fromString(adminId))
                .containsEntry("action", "ACCOUNT_DEACTIVATED").containsEntry("previous_value", "ENABLED")
                .containsEntry("new_value", "DISABLED").containsEntry("reason", "Fake listings"));
        assertThat(login(email, PASSWORD).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(me(sellerAccess).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(refresh(seller.get("refreshToken").asString()).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(jdbc.queryForList("""
                SELECT payload::text FROM outbox_events WHERE aggregate_id = ? AND event_type = 'user.updated'
                  AND status = 'PUBLISHED' AND (payload -> 'payload' ->> 'enabled')::boolean = false""",
                String.class, sellerId)).singleElement().satisfies(payload -> assertThat(payload)
                        .doesNotContainIgnoringCase(email).contains("\"role\": \"AGENT\"", "\"deleted\": false")));
    }

    @Test
    void anAdminRelabelsASellerAsAnAgentAndOtherServicesHearOfIt() {
        String adminEmail = uniqueEmail();
        String adminId = register(adminEmail, PASSWORD, null).getBody().get("user").get("id").asString();
        jdbc.update("UPDATE users SET role = 'ADMIN' WHERE id = ?::uuid", adminId);
        String admin = login(adminEmail, PASSWORD).getBody().get("accessToken").asString();
        String email = uniqueEmail();
        JsonNode owner = register(email, PASSWORD, "OWNER").getBody();
        String ownerId = owner.get("user").get("id").asString();
        Map<String, String> toAgent = Map.of("sellerType", "AGENT", "reason", "Posts as owner; RERA agent");

        assertThat(sellerType(owner.get("accessToken").asString(), ownerId, toAgent).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(sellerType(admin, ownerId, Map.of("sellerType", "AGENT")).getStatusCode())
                .as("a reason is required").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(sellerType(admin, ownerId, Map.of("sellerType", "BROKER", "reason", "x")).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        String seekerId = register(uniqueEmail(), PASSWORD, null).getBody().get("user").get("id").asString();
        ResponseEntity<JsonNode> seeker = sellerType(admin, seekerId, toAgent);
        assertThat(seeker.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(seeker.getBody().get("code").asString()).isEqualTo("not_a_seller");
        assertThat(adminAudit(ownerId)).isEmpty();

        ResponseEntity<JsonNode> relabelled = sellerType(admin, ownerId, toAgent);
        assertThat(relabelled.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(relabelled.getBody().get("sellerType").asString()).isEqualTo("AGENT");
        assertThat(relabelled.getBody().get("role").asString()).isEqualTo("AGENT");
        assertThat(sellerType(admin, ownerId, toAgent).getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(adminAudit(ownerId)).singleElement().satisfies(row -> assertThat(row)
                .containsEntry("actor_type", "ADMIN").containsEntry("actor_user_id", UUID.fromString(adminId))
                .containsEntry("action", "SELLER_TYPE_CHANGED").containsEntry("previous_value", "OWNER")
                .containsEntry("new_value", "AGENT").containsEntry("reason", "Posts as owner; RERA agent"));
        // The seller's next sign-in carries the new role; listing-service relabels from the event.
        assertThat(login(email, PASSWORD).getBody().get("user").get("role").asString()).isEqualTo("AGENT");
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(jdbc.queryForList("""
                SELECT payload -> 'payload' ->> 'role' FROM outbox_events
                WHERE aggregate_id = ? AND event_type = 'user.updated' AND status = 'PUBLISHED'""",
                String.class, ownerId)).containsExactly("AGENT"));

        // And back.
        assertThat(sellerType(admin, ownerId, Map.of("sellerType", "OWNER", "reason", "Appeal upheld"))
                .getBody().get("role").asString()).isEqualTo("OWNER");
        assertThat(adminAudit(ownerId)).hasSize(2);
    }

    // ---- helpers -----------------------------------------------------------------------------

    private ResponseEntity<JsonNode> sellerType(String access, String userId, Map<String, String> body) {
        return http.post().uri("/api/v1/admin/users/{id}/seller-type", userId)
                .header("Authorization", "Bearer " + access).body(body).retrieve().toEntity(JsonNode.class);
    }

    private ResponseEntity<JsonNode> deleteMe(String access, Map<String, String> body) {
        return http.method(org.springframework.http.HttpMethod.DELETE).uri("/api/v1/auth/me")
                .header("Authorization", "Bearer " + access).body(body).retrieve().toEntity(JsonNode.class);
    }

    private ResponseEntity<JsonNode> deactivate(String access, String userId) {
        return http.post().uri("/api/v1/admin/users/{id}/deactivate", userId)
                .header("Authorization", "Bearer " + access).retrieve().toEntity(JsonNode.class);
    }

    private ResponseEntity<JsonNode> forgot(Map<String, String> body, String ip) {
        return http.post().uri("/api/v1/auth/password/forgot").header("X-Forwarded-For", ip).body(body)
                .retrieve().toEntity(JsonNode.class);
    }

    private ResponseEntity<JsonNode> reset(Map<String, String> body) {
        return http.post().uri("/api/v1/auth/password/reset").header("X-Forwarded-For", randomIp()).body(body)
                .retrieve().toEntity(JsonNode.class);
    }

    private ResponseEntity<JsonNode> phoneRequest(String access, String phone) {
        return http.post().uri("/api/v1/auth/me/phone/request").header("Authorization", "Bearer " + access)
                .body(Map.of("phone", phone)).retrieve().toEntity(JsonNode.class);
    }

    private ResponseEntity<JsonNode> phoneVerify(String access, String phone, String code) {
        return http.post().uri("/api/v1/auth/me/phone/verify").header("Authorization", "Bearer " + access)
                .body(Map.of("phone", phone, "code", code)).retrieve().toEntity(JsonNode.class);
    }

    /** The one password-reset notification request recorded for the account. */
    private JsonNode resetRequest(String userId) {
        List<String> payloads = resetRequests(userId);
        assertThat(payloads).hasSize(1);
        return JSON.readTree(payloads.getFirst()).get("payload");
    }

    private JsonNode latestResetRequest(String userId) {
        return JSON.readTree(resetRequests(userId).getLast()).get("payload");
    }

    private List<String> resetRequests(String userId) {
        return jdbc.queryForList("""
                SELECT payload::text FROM outbox_events
                WHERE aggregate_id = ? AND topic = 'nivas.notification.v1'
                  AND payload -> 'payload' ->> 'template' LIKE 'auth.password_reset%' ORDER BY id""", String.class,
                userId);
    }

    /** The payload of the newest {@code user.updated} in the outbox for this user. */
    private JsonNode latestUserChanged(String userId) {
        return JSON.readTree(jdbc.queryForList("""
                SELECT payload::text FROM outbox_events WHERE aggregate_id = ? AND event_type = 'user.updated'
                ORDER BY id""", String.class, userId).getLast()).get("payload");
    }

    /** The {@code notification.requested} payloads of one template for a user, oldest first. */
    private List<JsonNode> notifications(String userId, String template) {
        return jdbc.queryForList("""
                SELECT payload::text FROM outbox_events
                WHERE aggregate_id = ? AND topic = 'nivas.notification.v1'
                  AND payload -> 'payload' ->> 'template' = ? ORDER BY id""", String.class, userId, template)
                .stream().map(json -> JSON.readTree(json).get("payload")).toList();
    }

    private String emailLinkToken(String userId) {
        List<JsonNode> links = notifications(userId, "auth.email_verify");
        assertThat(links).isNotEmpty();
        JsonNode link = links.getLast();
        String token = link.get("params").get("token").asString();
        assertThat(link.get("params").get("url").asString()).isEqualTo("/account/verify-email?t=" + token);
        return token;
    }

    private ResponseEntity<JsonNode> requestEmail(String access, String email) {
        return http.post().uri("/api/v1/auth/me/email").header("Authorization", "Bearer " + access)
                .body(Map.of("email", email)).retrieve().toEntity(JsonNode.class);
    }

    private ResponseEntity<JsonNode> verifyEmail(String token) {
        return http.post().uri("/api/v1/auth/email/verify").header("X-Forwarded-For", randomIp())
                .body(Map.of("token", token)).retrieve().toEntity(JsonNode.class);
    }

    private ResponseEntity<JsonNode> changePassword(String access, Map<String, String> body) {
        return http.post().uri("/api/v1/auth/me/password").header("Authorization", "Bearer " + access)
                .body(body).retrieve().toEntity(JsonNode.class);
    }

    private ResponseEntity<JsonNode> updateProfile(String access, Map<String, String> body) {
        return http.patch().uri("/api/v1/auth/me/profile").header("Authorization", "Bearer " + access)
                .body(body).retrieve().toEntity(JsonNode.class);
    }

    private static String randomIp() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        return "10." + r.nextInt(256) + "." + r.nextInt(256) + "." + r.nextInt(1, 255);
    }

    private static String randomMobile() {
        return "9" + String.format("%09d", ThreadLocalRandom.current().nextInt(1_000_000_000));
    }

    private static long timed(Runnable call) {
        long start = System.nanoTime();
        call.run();
        return (System.nanoTime() - start) / 1_000_000;
    }

    private static long median(List<Long> values) {
        List<Long> sorted = values.stream().sorted().toList();
        return (sorted.get((sorted.size() - 1) / 2) + sorted.get(sorted.size() / 2)) / 2;
    }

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
        return register(body, randomIp());
    }

    /** From {@code ip}: each test registers from its own address so the 20-an-hour limit (BE3-06) is its own. */
    private ResponseEntity<JsonNode> register(Map<String, Object> body, String ip) {
        return http.post().uri("/api/v1/auth/register").header("X-Forwarded-For", ip).body(body).retrieve()
                .toEntity(JsonNode.class);
    }

    private ResponseEntity<JsonNode> login(String email, String password) {
        return login(email, password, randomIp());
    }

    private ResponseEntity<JsonNode> login(String email, String password, String ip) {
        return http.post().uri("/api/v1/auth/login").header("X-Forwarded-For", ip)
                .body(Map.of("email", email, "password", password)).retrieve().toEntity(JsonNode.class);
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
            status = "WHATSAPP".equals(body.path("channel").asString()) ? whatsappSendStatus : otpSendStatus;
            response = switch (status) {
                case 202 -> "{\"resendAfterSeconds\":30,\"expiresInSeconds\":600}";
                case 429 -> {
                    exchange.getResponseHeaders().add("Retry-After", "42");
                    yield "{\"title\":\"Too Many Requests\"}";
                }
                case 503 -> "{\"code\":\"sms_unavailable\"}";
                case 400 -> "{\"code\":\"channel_unavailable\"}";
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
