package com.nivas.analytics.promotion;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * How many beacon events one IP may have counted per minute (§3.11: 120).
 *
 * <p>The IP is never stored: the Redis key is a SHA-256 of it and expires
 * after 60 seconds. When Redis cannot be reached the limit is not applied
 * (fail open): counting a few extra impressions is better than losing them all.
 */
@Component
public class IpEventLimiter {

    private static final Logger log = LoggerFactory.getLogger(IpEventLimiter.class);
    private static final Duration WINDOW = Duration.ofSeconds(60);
    private static final String PREFIX = "analytics:promotion-ip:";

    private final StringRedisTemplate redis;
    private final int perMinute;

    public IpEventLimiter(StringRedisTemplate redis, PromotionProperties properties) {
        this.redis = redis;
        this.perMinute = properties.ipEventsPerMinute();
    }

    /** Takes {@code events} from the IP's allowance; answers how many of them may be counted. */
    public int allow(String ip, int events) {
        if (events <= 0) {
            return 0;
        }
        try {
            String key = PREFIX + sha256(ip == null ? "" : ip);
            Long total = redis.opsForValue().increment(key, events);
            if (total == null) {
                return events;
            }
            if (total == events) {
                redis.expire(key, WINDOW);
            }
            long before = total - events;
            return (int) Math.max(0, Math.min(events, perMinute - before));
        } catch (RuntimeException ex) {
            log.debug("Promotion IP limit unavailable, counting without it: {}", ex.toString());
            return events;
        }
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is required", ex);
        }
    }
}
