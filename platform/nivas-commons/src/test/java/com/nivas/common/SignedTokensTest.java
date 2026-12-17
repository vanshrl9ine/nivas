package com.nivas.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class SignedTokensTest {

    private static final Instant NOW = Instant.parse("2026-12-16T10:00:00Z");
    private static final String SECRET_A = "a-test-secret-that-is-long-enough-0001";
    private static final String SECRET_B = "b-test-secret-that-is-long-enough-0002";
    private static final String SECRET_C = "c-test-secret-that-is-long-enough-0003";

    private final MutableClock clock = new MutableClock(NOW);

    private SignedTokens tokens(String promoCurrent, String promoPrevious) {
        return new SignedTokens(Map.of(
                SignedTokens.PROMO, new SignedTokens.PurposeSecrets(promoCurrent, promoPrevious),
                SignedTokens.UNSUBSCRIBE, new SignedTokens.PurposeSecrets(SECRET_C, null)), clock);
    }

    private static Map<String, Object> promoClaims() {
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("p", "0b1f2e3d-4c5b-4a69-8877-665544332211");
        claims.put("s", "SEARCH_TOP");
        claims.put("l", "19574e64-c30e-413e-8464-0b9e785fc5af");
        claims.put("k", "bengaluru");
        claims.put("n", 1);
        claims.put("c", "WEB");
        return claims;
    }

    private static String b64(String s) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String decodePayload(String token) {
        return new String(Base64.getUrlDecoder().decode(token.split("\\.")[1]), StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("round trip: the payload has u, the claims, iat and exp, in that order")
    void roundTrip() {
        SignedTokens t = tokens(SECRET_A, null);

        String token = t.sign(SignedTokens.PROMO, promoClaims(), SignedTokens.PROMO_WEB_TTL);

        assertThat(token).startsWith("v1.").matches("v1\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+");
        assertThat(decodePayload(token)).isEqualTo(
                "{\"u\":\"promo\",\"p\":\"0b1f2e3d-4c5b-4a69-8877-665544332211\",\"s\":\"SEARCH_TOP\","
                        + "\"l\":\"19574e64-c30e-413e-8464-0b9e785fc5af\",\"k\":\"bengaluru\",\"n\":1,\"c\":\"WEB\","
                        + "\"iat\":" + NOW.getEpochSecond() + ",\"exp\":" + (NOW.getEpochSecond() + 86_400) + "}");

        Map<String, Object> payload = t.verify(SignedTokens.PROMO, token).orElseThrow();
        assertThat(payload).containsEntry("u", "promo").containsEntry("s", "SEARCH_TOP")
                .containsEntry("l", "19574e64-c30e-413e-8464-0b9e785fc5af").containsEntry("n", 1);
        assertThat(((Number) payload.get("iat")).longValue()).isEqualTo(NOW.getEpochSecond());
        assertThat(((Number) payload.get("exp")).longValue()).isEqualTo(NOW.getEpochSecond() + 86_400);
        assertThatThrownBy(() -> payload.put("x", 1)).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    @DisplayName("the signature is HMAC-SHA256 over \"v1.\" + the encoded payload, base64url without padding")
    void formatMatchesTheContract() throws Exception {
        String token = tokens(SECRET_A, null).sign(SignedTokens.PROMO, Map.of(), Duration.ofMinutes(5));
        String[] parts = token.split("\\.");

        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(SECRET_A.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String expected = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal(("v1." + parts[1]).getBytes(StandardCharsets.US_ASCII)));

        assertThat(parts).hasSize(3);
        assertThat(parts[2]).isEqualTo(expected);
    }

    @Test
    @DisplayName("a tampered payload fails")
    void tamperedPayload() {
        SignedTokens t = tokens(SECRET_A, null);
        String token = t.sign(SignedTokens.PROMO, promoClaims(), SignedTokens.PROMO_WEB_TTL);
        String[] parts = token.split("\\.");
        String forgedPayload = b64(decodePayload(token).replace("bengaluru", "mumbai"));

        assertThat(t.verify(SignedTokens.PROMO, "v1." + forgedPayload + "." + parts[2])).isEmpty();
    }

    @Test
    @DisplayName("a tampered signature fails, including another spelling of the same bytes")
    void tamperedSignature() {
        SignedTokens t = tokens(SECRET_A, null);
        String token = t.sign(SignedTokens.PROMO, promoClaims(), SignedTokens.PROMO_WEB_TTL);
        char lastChar = token.charAt(token.length() - 1);
        String flipped = token.substring(0, token.length() - 1) + (lastChar == 'A' ? 'B' : 'A');

        assertThat(t.verify(SignedTokens.PROMO, flipped)).isEmpty();
        assertThat(t.verify(SignedTokens.PROMO, token + "=")).isEmpty();
        assertThat(t.verify(SignedTokens.PROMO, token + "A")).isEmpty();
        assertThat(t.verify(SignedTokens.PROMO, token.substring(0, token.lastIndexOf('.')))).isEmpty();
    }

    @Test
    @DisplayName("a token signed with another secret fails")
    void foreignSecret() {
        String forged = tokens(SECRET_B, null).sign(SignedTokens.PROMO, promoClaims(), SignedTokens.PROMO_WEB_TTL);

        assertThat(tokens(SECRET_A, null).verify(SignedTokens.PROMO, forged)).isEmpty();
    }

    @Test
    @DisplayName("an expired token fails: valid until the second before exp")
    void expired() {
        SignedTokens t = tokens(SECRET_A, null);
        String token = t.sign(SignedTokens.PROMO, promoClaims(), Duration.ofHours(1));

        clock.set(NOW.plusSeconds(3_599));
        assertThat(t.verify(SignedTokens.PROMO, token)).isPresent();
        clock.set(NOW.plusSeconds(3_600));
        assertThat(t.verify(SignedTokens.PROMO, token)).isEmpty();
        clock.set(NOW.plus(Duration.ofDays(2)));
        assertThat(t.verify(SignedTokens.PROMO, token)).isEmpty();
    }

    @Test
    @DisplayName("a token for one purpose never verifies as another, even with the same secret")
    void wrongPurpose() {
        SignedTokens sharedSecret = new SignedTokens(Map.of(
                SignedTokens.PROMO, new SignedTokens.PurposeSecrets(SECRET_A, null),
                SignedTokens.UNSUBSCRIBE, new SignedTokens.PurposeSecrets(SECRET_A, null)), clock);

        String promo = sharedSecret.sign(SignedTokens.PROMO, promoClaims(), SignedTokens.PROMO_WEB_TTL);
        String unsub = sharedSecret.sign(SignedTokens.UNSUBSCRIBE, Map.of("s", "x"), SignedTokens.UNSUBSCRIBE_TTL);

        assertThat(sharedSecret.verify(SignedTokens.UNSUBSCRIBE, promo)).isEmpty();
        assertThat(sharedSecret.verify(SignedTokens.PROMO, unsub)).isEmpty();
        assertThat(sharedSecret.verify(SignedTokens.PROMO, promo)).isPresent();

        SignedTokens separate = tokens(SECRET_A, null);
        assertThat(separate.verify(SignedTokens.UNSUBSCRIBE,
                separate.sign(SignedTokens.PROMO, promoClaims(), SignedTokens.PROMO_WEB_TTL))).isEmpty();
    }

    @Test
    @DisplayName("rotation: a token signed with the previous secret verifies; signing uses the current one")
    void rotation() {
        String oldToken = tokens(SECRET_B, null).sign(SignedTokens.PROMO, promoClaims(), SignedTokens.PROMO_WEB_TTL);
        SignedTokens rotating = tokens(SECRET_A, SECRET_B);

        assertThat(rotating.verify(SignedTokens.PROMO, oldToken)).isPresent();

        String newToken = rotating.sign(SignedTokens.PROMO, promoClaims(), SignedTokens.PROMO_WEB_TTL);
        assertThat(tokens(SECRET_A, null).verify(SignedTokens.PROMO, newToken)).isPresent();
        assertThat(tokens(SECRET_B, null).verify(SignedTokens.PROMO, newToken)).isEmpty();

        // Rotation finished: the previous secret is dropped and its tokens stop verifying.
        assertThat(tokens(SECRET_A, null).verify(SignedTokens.PROMO, oldToken)).isEmpty();
    }

    @Test
    @DisplayName("garbage never throws; it is simply not a token")
    void garbage() {
        SignedTokens t = tokens(SECRET_A, null);
        String valid = t.sign(SignedTokens.PROMO, promoClaims(), SignedTokens.PROMO_WEB_TTL);

        for (String bad : new String[] { null, "", ".", "..", "v1", "v1..", "v2" + valid.substring(2),
                "v1.!!!.???", "v1.e30", "v1.e30.e30.e30", "v1." + b64("not json") + ".abc", "v1.ä.b",
                valid.replace('.', ' '), "v1." + "a".repeat(SignedTokens.MAX_TOKEN_LENGTH) + ".b" }) {
            assertThat(t.verify(SignedTokens.PROMO, bad)).as("%s", bad).isEmpty();
        }
    }

    @Test
    @DisplayName("a correctly signed payload without exp, or that is not an object, is refused")
    void signedButIncomplete() throws Exception {
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(SECRET_A.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        SignedTokens t = tokens(SECRET_A, null);

        for (String json : new String[] { "{\"u\":\"promo\"}", "{\"u\":\"promo\",\"exp\":\"never\"}", "[1,2]",
                "\"promo\"", "null" }) {
            String signed = "v1." + b64(json);
            String token = signed + "." + Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(mac.doFinal(signed.getBytes(StandardCharsets.US_ASCII)));
            assertThat(t.verify(SignedTokens.PROMO, token)).as(json).isEmpty();
        }
    }

    @Test
    @DisplayName("misuse is a programming error: unknown purpose, reserved claim, non-positive TTL, short secret")
    void misuse() {
        SignedTokens t = tokens(SECRET_A, null);
        Map<String, Object> reserved = new HashMap<>(promoClaims());
        reserved.put("exp", 1);

        assertThatThrownBy(() -> t.sign("nope", Map.of(), Duration.ofMinutes(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> t.verify("nope", "v1.a.b")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> t.sign(SignedTokens.PROMO, reserved, Duration.ofMinutes(1)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("reserved");
        assertThatThrownBy(() -> t.sign(SignedTokens.PROMO, Map.of(), Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SignedTokens(Map.of(SignedTokens.PROMO,
                new SignedTokens.PurposeSecrets("too-short", null)), clock))
                .isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining("too-short");
        assertThat(t.sign(SignedTokens.PROMO, null, Duration.ofMinutes(1))).startsWith("v1.");
    }

    @Test
    @DisplayName("from the environment: every purpose, dev-only defaults, _PREVIOUS honoured")
    void fromEnvironment() {
        Map<String, String> env = Map.of(
                "NIVAS_ENV", "local",
                "NIVAS_PROMOTION_TOKEN_SECRET", SECRET_A,
                "NIVAS_PROMOTION_TOKEN_SECRET_PREVIOUS", SECRET_B,
                "NIVAS_UNSUBSCRIBE_TOKEN_SECRET_PREVIOUS", "   ");
        SignedTokens t = SignedTokens.fromEnvironment(env::get, clock);

        assertThat(t.purposes()).containsExactlyInAnyOrder("promo", "unsub", "smscb", "leadverify");
        String fromOld = tokens(SECRET_B, null).sign(SignedTokens.PROMO, Map.of(), Duration.ofMinutes(1));
        assertThat(t.verify(SignedTokens.PROMO, fromOld)).isPresent();

        SignedTokens dev = SignedTokens.withDevSecrets(clock);
        String unsub = dev.sign(SignedTokens.UNSUBSCRIBE, Map.of("id", UUID.randomUUID()), Duration.ofMinutes(1));
        assertThat(t.verify(SignedTokens.UNSUBSCRIBE, unsub)).isPresent();
        assertThat(SignedTokens.devSecret(SignedTokens.LEAD_VERIFY)).contains(SignedTokens.DEV_SECRET_MARKER)
                .hasSizeGreaterThanOrEqualTo(SignedTokens.MIN_SECRET_BYTES);
        assertThat(new SignedTokens.PurposeSecrets(SECRET_A, null).toString()).doesNotContain(SECRET_A);
    }

    @Test
    @DisplayName("production, secret unset: no dev fallback, the purpose is absent and sign/verify throw (B1-W0-1)")
    void productionUnsetSecretFailsClosed() {
        for (String env : new String[] { "production", " Production ", "PRODUCTION" }) {
            SignedTokens t = SignedTokens.fromEnvironment(
                    Map.of("NIVAS_ENV", env, "NIVAS_PROMOTION_TOKEN_SECRET", SECRET_A)::get, clock);

            assertThat(t.purposes()).containsExactly("promo");
            String forged = SignedTokens.withDevSecrets(clock).sign(SignedTokens.LEAD_VERIFY, Map.of(),
                    Duration.ofMinutes(1));
            assertThatThrownBy(() -> t.verify(SignedTokens.LEAD_VERIFY, forged))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> t.sign(SignedTokens.UNSUBSCRIBE, Map.of(), Duration.ofMinutes(1)))
                    .isInstanceOf(IllegalArgumentException.class);
            // A dev-signed promo token is not accepted either.
            String devPromo = SignedTokens.withDevSecrets(clock).sign(SignedTokens.PROMO, Map.of(),
                    Duration.ofMinutes(1));
            assertThat(t.verify(SignedTokens.PROMO, devPromo)).isEmpty();
        }
    }

    @Test
    @DisplayName("production, dev-only or change-me value (current or previous): start-up refused, variable named, value not")
    void productionDevelopmentValueRefused() {
        String dev = SignedTokens.devSecret(SignedTokens.PROMO);
        assertThatThrownBy(() -> SignedTokens.fromEnvironment(
                Map.of("NIVAS_ENV", "production", "NIVAS_PROMOTION_TOKEN_SECRET", dev)::get, clock))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("NIVAS_PROMOTION_TOKEN_SECRET")
                .hasMessageNotContaining(dev);
        String placeholder = "please-change-me-0123456789-0123456789";
        assertThatThrownBy(() -> SignedTokens.fromEnvironment(Map.of("NIVAS_ENV", "production",
                "NIVAS_LEAD_VERIFY_SECRET", SECRET_A, "NIVAS_LEAD_VERIFY_SECRET_PREVIOUS", placeholder)::get, clock))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("NIVAS_LEAD_VERIFY_SECRET_PREVIOUS")
                .hasMessageNotContaining(placeholder);
    }

    @Test
    @DisplayName("local, ci and test: unset falls back to dev-only, dev values are accepted")
    void developmentEnvironments() {
        for (String env : new String[] { "local", "ci", "test", " CI ", "Local" }) {
            SignedTokens t = SignedTokens.fromEnvironment(Map.of("NIVAS_ENV", env,
                    "NIVAS_SMS_CALLBACK_SECRET", SignedTokens.devSecret(SignedTokens.SMS_CALLBACK))::get, clock);
            assertThat(t.purposes()).containsExactlyInAnyOrder("promo", "unsub", "smscb", "leadverify");
        }
        assertThat(SignedTokens.isDevelopmentSecret(SECRET_A)).isFalse();
        assertThat(SignedTokens.isDevelopmentSecret(null)).isFalse();
        assertThat(SignedTokens.isDevelopmentSecret("DEV-ONLY-x")).isTrue();
    }

    @Test
    @DisplayName("B1-W1-10: staging, any other value or NIVAS_ENV unset: no dev fallback, dev values refused")
    void everyOtherEnvironmentIsReal() {
        java.util.List<Map<String, String>> environments = java.util.List.of(
                Map.of("NIVAS_ENV", "staging"), Map.of("NIVAS_ENV", "uat"), Map.of("NIVAS_ENV", ""), Map.of());
        for (Map<String, String> base : environments) {
            Map<String, String> env = new java.util.HashMap<>(base);
            env.put("NIVAS_PROMOTION_TOKEN_SECRET", SECRET_A);
            SignedTokens t = SignedTokens.fromEnvironment(env::get, clock);
            assertThat(t.purposes()).as("%s", base).containsExactly("promo");
            String forged = SignedTokens.withDevSecrets(clock).sign(SignedTokens.UNSUBSCRIBE, Map.of(),
                    Duration.ofMinutes(1));
            assertThatThrownBy(() -> t.verify(SignedTokens.UNSUBSCRIBE, forged))
                    .isInstanceOf(IllegalArgumentException.class);

            env.put("NIVAS_SMS_CALLBACK_SECRET", SignedTokens.devSecret(SignedTokens.SMS_CALLBACK));
            assertThatThrownBy(() -> SignedTokens.fromEnvironment(env::get, clock))
                    .as("%s", base).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("NIVAS_SMS_CALLBACK_SECRET");
        }
    }

    @Test
    @DisplayName("the comparison is constant-time: MessageDigest.isEqual over the canonical encoding")
    void constantTimeComparison() throws Exception {
        // Timing cannot be asserted reliably in a unit test, so pin the implementation instead.
        // Surefire runs with the module directory as the working directory.
        String source = java.nio.file.Files.readString(
                java.nio.file.Path.of("src/main/java/com/nivas/common/SignedTokens.java"));

        assertThat(source).contains("MessageDigest.isEqual(presented");
        assertThat(source).doesNotContain(".equals(signature").doesNotContain("Arrays.equals");
    }

    /** A clock the test can move. */
    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void set(Instant instant) {
            now = instant;
        }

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
            return now;
        }
    }
}
