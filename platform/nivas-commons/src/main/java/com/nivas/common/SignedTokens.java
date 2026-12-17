package com.nivas.common;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Short, stateless, signed tokens for links and beacons that must not be forged:
 * promotion impressions and clicks, unsubscribe links, SMS delivery callbacks and
 * lead verification.
 *
 * <p>Format: {@code v1.<b64url(payload JSON)>.<b64url(HMAC-SHA256(secret, "v1." + b64url(payload)))>},
 * base64url without padding. Every payload carries the purpose {@code u}, the
 * issue time {@code iat} and the expiry {@code exp} (both epoch seconds) next to
 * the caller's claims.
 *
 * <p>Rules this class guarantees:
 * <ul>
 *   <li>each purpose has its own secret, and the purpose is also inside the
 *       signed payload, so a token for one purpose never verifies as another,
 *       even if two purposes were configured with the same secret;</li>
 *   <li>rotation: verification accepts the current secret and, when set, the
 *       {@code …_SECRET_PREVIOUS} one; signing always uses the current one;</li>
 *   <li>the signature is compared in constant time
 *       ({@link MessageDigest#isEqual}) against its canonical encoding, so a
 *       token has exactly one valid spelling and can serve as a de-duplication
 *       key;</li>
 *   <li>{@link #verify} never throws on hostile input: anything forged, tampered,
 *       expired, of another purpose or malformed is simply empty.</li>
 * </ul>
 *
 * <p>Tokens are signed, not encrypted: never put personal data in the claims.
 * Claims are JSON, so numbers come back as {@code Integer} or {@code Long} and
 * UUIDs as strings.
 *
 * <p>Services get one from {@code NivasTokensAutoConfiguration}, built from the
 * environment by {@link #fromEnvironment}. Local and CI runs use built-in
 * {@code dev-only-…} secrets; production never does (see {@link #fromEnvironment}).
 */
public final class SignedTokens {

    /** Promotion impression and click tokens: search-service issues, analytics-service verifies. */
    public static final String PROMO = "promo";
    /** Unsubscribe links: engagement-service and notification-service, each verifying its own. */
    public static final String UNSUBSCRIBE = "unsub";
    /** SMS delivery-status callbacks: notification-service. */
    public static final String SMS_CALLBACK = "smscb";
    /** Lead verification: lead-service. */
    public static final String LEAD_VERIFY = "leadverify";

    /** TTL of a promotion token shown on the web or in the app (outlives ISR and CDN caching). */
    public static final Duration PROMO_WEB_TTL = Duration.ofHours(24);
    /** TTL of a promotion token in an email. */
    public static final Duration PROMO_EMAIL_TTL = Duration.ofDays(30);
    public static final Duration UNSUBSCRIBE_TTL = Duration.ofDays(180);
    public static final Duration SMS_CALLBACK_TTL = Duration.ofDays(7);
    public static final Duration LEAD_VERIFY_TTL = Duration.ofDays(30);

    /** The environment variable holding each purpose's current secret; {@code <name>_PREVIOUS} holds the old one. */
    public static final Map<String, String> SECRET_ENV = Map.of(
            PROMO, "NIVAS_PROMOTION_TOKEN_SECRET",
            UNSUBSCRIBE, "NIVAS_UNSUBSCRIBE_TOKEN_SECRET",
            SMS_CALLBACK, "NIVAS_SMS_CALLBACK_SECRET",
            LEAD_VERIFY, "NIVAS_LEAD_VERIFY_SECRET");

    /** Marks a built-in development secret; the production guard refuses any secret containing it. */
    public static final String DEV_SECRET_MARKER = "dev-only";

    /** HMAC-SHA256 keys shorter than this are refused. */
    public static final int MIN_SECRET_BYTES = 32;

    /** Longer input is rejected before any work is done; real tokens are a few hundred characters. */
    public static final int MAX_TOKEN_LENGTH = 2048;

    /** Payload keys this class owns; callers may not set them as claims. */
    public static final Set<String> RESERVED_CLAIMS = Set.of("u", "iat", "exp");

    private static final String VERSION = "v1";
    private static final String ALGORITHM = "HmacSHA256";
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64_DECODER = Base64.getUrlDecoder();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<LinkedHashMap<String, Object>> MAP = new TypeReference<>() {
    };

    /**
     * The secrets of one purpose.
     *
     * @param current  signs new tokens and verifies
     * @param previous only verifies, during a rotation; null when not rotating
     */
    public record PurposeSecrets(String current, String previous) {

        public PurposeSecrets {
            Objects.requireNonNull(current, "current secret");
            if (previous != null && previous.isBlank()) {
                previous = null;
            }
        }

        @Override
        public String toString() {
            return "PurposeSecrets[redacted]";
        }
    }

    private final Map<String, Keys> keys;
    private final Clock clock;

    /**
     * @param secrets the secrets for every purpose this instance may sign or
     *                verify; each must be at least {@link #MIN_SECRET_BYTES} bytes
     * @param clock   the time source for {@code iat}, {@code exp} and expiry checks
     */
    public SignedTokens(Map<String, PurposeSecrets> secrets, Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
        Map<String, Keys> built = new LinkedHashMap<>();
        secrets.forEach((purpose, s) -> {
            if (purpose == null || purpose.isBlank()) {
                throw new IllegalArgumentException("A token purpose must not be blank");
            }
            built.put(purpose, new Keys(key(purpose, "current", s.current()),
                    s.previous() == null ? null : key(purpose, "previous", s.previous())));
        });
        this.keys = Map.copyOf(built);
    }

    /**
     * Builds the tokens for every known purpose ({@link #SECRET_ENV}) from
     * environment lookups, e.g. {@code environment::getProperty}.
     *
     * <p>Outside production ({@code NIVAS_ENV} not {@code production}) a purpose
     * whose secret is unset gets its built-in {@code dev-only} secret, so local
     * runs and tests need no configuration.
     *
     * <p>In production there is no fallback: a purpose whose secret is unset is
     * left out, so {@link #sign} and {@link #verify} for it throw and the
     * endpoint using it fails closed (and {@code nivas.tokens.required-purposes}
     * refuses start-up for the purposes a service needs). A configured secret,
     * current or {@code _PREVIOUS}, that is still a development value
     * ({@code dev-only} or {@code change-me}) refuses start-up. Messages name
     * the variable, never the value.
     *
     * @throws IllegalStateException in production, for a development secret
     */
    public static SignedTokens fromEnvironment(Function<String, String> lookup, Clock clock) {
        // Development secrets only in local, ci and test (B1-W1-10); staging,
        // production and an unset NIVAS_ENV never fall back to them.
        boolean development = NivasEnvironment.isDevelopment(lookup.apply(NivasEnvironment.VARIABLE));
        Map<String, PurposeSecrets> secrets = new LinkedHashMap<>();
        SECRET_ENV.forEach((purpose, env) -> {
            String current = blankToNull(lookup.apply(env));
            String previous = blankToNull(lookup.apply(env + "_PREVIOUS"));
            if (!development) {
                refuseDevelopmentValue(env, current);
                refuseDevelopmentValue(env + "_PREVIOUS", previous);
                if (current == null) {
                    // Left out: sign/verify for this purpose throw, so whatever
                    // uses it fails closed instead of trusting a public secret.
                    return;
                }
            } else if (current == null) {
                current = devSecret(purpose);
            }
            secrets.put(purpose, new PurposeSecrets(current, previous));
        });
        return new SignedTokens(secrets, clock);
    }

    /** Whether a secret is one of the built-in or placeholder development values. */
    public static boolean isDevelopmentSecret(String secret) {
        if (secret == null) {
            return false;
        }
        String s = secret.toLowerCase(java.util.Locale.ROOT);
        return s.contains(DEV_SECRET_MARKER) || s.contains("change-me");
    }

    private static void refuseDevelopmentValue(String variable, String value) {
        if (isDevelopmentSecret(value)) {
            throw new IllegalStateException(variable + " still has a development value (dev-only or change-me); "
                    + "set a real secret for production");
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    /** Every known purpose with its built-in development secret; for tests and local runs. */
    public static SignedTokens withDevSecrets(Clock clock) {
        return fromEnvironment(name -> NivasEnvironment.VARIABLE.equals(name) ? "local" : null, clock);
    }

    /** The built-in development secret of a purpose. */
    public static String devSecret(String purpose) {
        return DEV_SECRET_MARKER + "-" + purpose + "-token-secret-change-me-0123456789";
    }

    /**
     * Signs a token.
     *
     * @param purpose one of the configured purposes, e.g. {@link #PROMO}
     * @param claims  the caller's claims; must not use {@link #RESERVED_CLAIMS};
     *                may be null or empty
     * @param ttl     how long the token is valid; positive
     * @throws IllegalArgumentException for an unknown purpose, a reserved claim
     *                                  or a non-positive TTL
     */
    public String sign(String purpose, Map<String, Object> claims, Duration ttl) {
        Keys purposeKeys = keysFor(purpose);
        if (ttl == null || ttl.isNegative() || ttl.isZero()) {
            throw new IllegalArgumentException("A token TTL must be positive");
        }
        long now = clock.instant().getEpochSecond();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("u", purpose);
        if (claims != null) {
            claims.forEach((name, value) -> {
                if (RESERVED_CLAIMS.contains(name)) {
                    throw new IllegalArgumentException("Claim '" + name + "' is reserved");
                }
                payload.put(name, value);
            });
        }
        payload.put("iat", now);
        payload.put("exp", now + ttl.toSeconds());

        String body;
        try {
            body = B64.encodeToString(JSON.writeValueAsBytes(payload));
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("Token claims must be serialisable as JSON", ex);
        }
        String signed = VERSION + "." + body;
        return signed + "." + signature(purposeKeys.current(), signed);
    }

    /**
     * Verifies a token for a purpose.
     *
     * @return the whole payload ({@code u}, {@code iat}, {@code exp} and the
     *         claims), unmodifiable; empty when the token is missing, malformed,
     *         forged, tampered with, expired or of another purpose
     * @throws IllegalArgumentException for a purpose this instance has no secret
     *                                  for, which is a programming error, not
     *                                  bad input
     */
    public Optional<Map<String, Object>> verify(String purpose, String token) {
        Keys purposeKeys = keysFor(purpose);
        if (token == null || token.isEmpty() || token.length() > MAX_TOKEN_LENGTH || !wellFormed(token)) {
            return Optional.empty();
        }
        int first = token.indexOf('.');
        int last = token.lastIndexOf('.');
        if (first < 0 || first == last || !VERSION.equals(token.substring(0, first))) {
            return Optional.empty();
        }
        String signed = token.substring(0, last);
        byte[] presented = token.substring(last + 1).getBytes(StandardCharsets.US_ASCII);
        boolean current = MessageDigest.isEqual(presented, signatureBytes(purposeKeys.current(), signed));
        boolean previous = purposeKeys.previous() != null
                && MessageDigest.isEqual(presented, signatureBytes(purposeKeys.previous(), signed));
        if (!current && !previous) {
            return Optional.empty();
        }

        Map<String, Object> payload;
        try {
            payload = JSON.readValue(B64_DECODER.decode(token.substring(first + 1, last)), MAP);
        } catch (IllegalArgumentException | JacksonException ex) {
            return Optional.empty();
        }
        if (payload == null || !purpose.equals(payload.get("u"))) {
            return Optional.empty();
        }
        if (!(payload.get("exp") instanceof Number exp)
                || clock.instant().getEpochSecond() >= exp.longValue()) {
            return Optional.empty();
        }
        return Optional.of(Collections.unmodifiableMap(payload));
    }

    /** The purposes this instance can sign and verify. */
    public Set<String> purposes() {
        return keys.keySet();
    }

    private Keys keysFor(String purpose) {
        Keys purposeKeys = purpose == null ? null : keys.get(purpose);
        if (purposeKeys == null) {
            throw new IllegalArgumentException("No secret configured for token purpose '" + purpose + "'");
        }
        return purposeKeys;
    }

    /** Only the base64url alphabet and the two dots: no padding, whitespace or anything else. */
    private static boolean wellFormed(String token) {
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static SecretKeySpec key(String purpose, String which, String secret) {
        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < MIN_SECRET_BYTES) {
            // Never echo the secret, not even its length beyond the rule.
            throw new IllegalArgumentException("The " + which + " secret for token purpose '" + purpose
                    + "' must be at least " + MIN_SECRET_BYTES + " bytes");
        }
        return new SecretKeySpec(bytes, ALGORITHM);
    }

    private static String signature(SecretKeySpec key, String signed) {
        return B64.encodeToString(mac(key, signed));
    }

    private static byte[] signatureBytes(SecretKeySpec key, String signed) {
        return signature(key, signed).getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] mac(SecretKeySpec key, String signed) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(key);
            return mac.doFinal(signed.getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 is required but unavailable", ex);
        }
    }

    private record Keys(SecretKeySpec current, SecretKeySpec previous) {
    }
}
