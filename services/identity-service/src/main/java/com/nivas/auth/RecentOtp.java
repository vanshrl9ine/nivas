package com.nivas.auth;

import java.time.Duration;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Remembers, for 10 minutes, that an account just proved control of its phone
 * with a code (phone sign-in, or confirming a number). That is the re-auth a
 * phone-only account, which has no password, gives for deleting the account
 * (F-31) and, from BE3-16, for setting a password.
 *
 * <p>Redis with a TTL rather than a column: the fact is short-lived by
 * definition. If Redis is unavailable the marker is simply absent, so the
 * caller is asked for the password instead: it fails closed.
 */
@Component
public class RecentOtp {

    private static final Logger log = LoggerFactory.getLogger(RecentOtp.class);

    static final Duration WINDOW = Duration.ofMinutes(10);
    private static final String PREFIX = "identity:recent-otp:";

    private final StringRedisTemplate redis;

    public RecentOtp(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public void record(UUID userId) {
        try {
            redis.opsForValue().set(PREFIX + userId, "1", WINDOW);
        } catch (DataAccessException ex) {
            log.warn("Could not record a verified code for user {}: {}", userId, ex.getMessage());
        }
    }

    public boolean within(UUID userId) {
        try {
            return Boolean.TRUE.equals(redis.hasKey(PREFIX + userId));
        } catch (DataAccessException ex) {
            log.warn("Could not check for a recently verified code for user {}: {}", userId, ex.getMessage());
            return false;
        }
    }

    public void forget(UUID userId) {
        try {
            redis.delete(PREFIX + userId);
        } catch (DataAccessException ex) {
            log.warn("Could not clear the verified-code marker for user {}: {}", userId, ex.getMessage());
        }
    }
}
