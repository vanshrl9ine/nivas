package com.nivas.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations.TypedTuple;
import org.springframework.stereotype.Component;

import com.nivas.common.exception.RateLimitExceededException;
import com.nivas.common.ratelimit.RateLimitSubject;

/**
 * Failed-login throttling (BE3-06, backlog §3.7): after 10 failed sign-ins for
 * one email, or 50 from one address, inside 15 minutes, every sign-in for that
 * email (or from that address) is refused with 429 until the oldest failure
 * leaves the window, the right password included. Only failures count, so a
 * person signing in on several devices is never locked out by their successes.
 *
 * <p>Keyed by a hash of the normalised email whether or not an account exists,
 * so the limit itself reveals nothing about which emails are registered. A
 * sliding window in a Redis sorted set, like the commons limiter; it fails open
 * when Redis is unreachable, as that one does. Requests the gateway marks as
 * coming from the website's own servers share a handful of addresses, so the
 * per-address limit does not apply to them (the per-email one still does).
 */
@Component
public class LoginThrottle {

    private static final Logger log = LoggerFactory.getLogger(LoginThrottle.class);
    private static final String KEY_PREFIX = "nivas:login-fail:";

    /**
     * @param failuresPerAccount failed sign-ins per email per window before 429
     * @param failuresPerIp      failed sign-ins per client address per window before 429
     * @param window             the sliding window
     * @param registrationsPerIp accounts one client address may create per hour
     */
    @ConfigurationProperties(prefix = "nivas.identity.throttle")
    public record Properties(@DefaultValue("10") int failuresPerAccount, @DefaultValue("50") int failuresPerIp,
            @DefaultValue("15m") Duration window, @DefaultValue("20") int registrationsPerIp) {
    }

    private final StringRedisTemplate redis;
    private final Properties properties;
    private final Clock clock;

    public LoginThrottle(StringRedisTemplate redis, Properties properties, Clock clock) {
        this.redis = redis;
        this.properties = properties;
        this.clock = clock;
    }

    public Properties properties() {
        return properties;
    }

    /** Throws 429 when this email or this address has used up its failures. */
    public void check(String email, String ipSubject) {
        refuseIfSpent(accountKey(email), properties.failuresPerAccount());
        if (!RateLimitSubject.TRUSTED_EDGE.equals(ipSubject)) {
            refuseIfSpent(ipKey(ipSubject), properties.failuresPerIp());
        }
    }

    /** Records one failed sign-in against the email and the address. */
    public void failed(String email, String ipSubject) {
        record(accountKey(email));
        if (!RateLimitSubject.TRUSTED_EDGE.equals(ipSubject)) {
            record(ipKey(ipSubject));
        }
    }

    private void refuseIfSpent(String key, int limit) {
        long now = clock.millis();
        long window = properties.window().toMillis();
        try {
            redis.opsForZSet().removeRangeByScore(key, 0, now - window);
            Long used = redis.opsForZSet().zCard(key);
            if (used == null || used < limit) {
                return;
            }
            Set<TypedTuple<String>> oldest = redis.opsForZSet().rangeWithScores(key, 0, 0);
            long retryAfter = window;
            if (oldest != null && !oldest.isEmpty()) {
                Double score = oldest.iterator().next().getScore();
                if (score != null) {
                    retryAfter = Math.max(1000, score.longValue() + window - now);
                }
            }
            throw new RateLimitExceededException(
                    "Too many failed sign-ins. Try again in %d minutes, or reset your password."
                            .formatted(Math.max(1, (retryAfter + 59_999) / 60_000)),
                    Duration.ofMillis(retryAfter));
        } catch (RateLimitExceededException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            log.warn("Login throttle check failed; allowing the attempt", ex);
        }
    }

    private void record(String key) {
        long now = clock.millis();
        try {
            redis.opsForZSet().add(key, now + "-" + UUID.randomUUID(), now);
            redis.expire(key, properties.window());
        } catch (RuntimeException ex) {
            log.warn("Could not record a failed sign-in", ex);
        }
    }

    private static String accountKey(String email) {
        return KEY_PREFIX + "account:" + sha256(email == null ? "" : email.trim().toLowerCase(Locale.ROOT));
    }

    private static String ipKey(String ipSubject) {
        return KEY_PREFIX + "ip:" + ipSubject;
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
