package com.nivas.shortlist;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

/**
 * The last few listings someone looked at.
 *
 * <p>Redis, not Postgres — the opposite call to the shortlist next door, and for
 * a reason worth stating. A shortlist is curated and expected to survive; losing
 * it is a support ticket. Recently-viewed is a by-product of browsing that
 * nobody would miss, it is written on the hottest path in the product (every
 * detail-page load), and it is capped at twenty. Paying for a durable row per
 * page view to store something disposable would be the wrong trade in both
 * directions.
 *
 * <p>Fed by {@code nivas.listing-views.v1} rather than called from the detail
 * page, so a page view never waits on this service. That changes one thing:
 * the monolith's list (remove, push left, trim) assumed views arrived in the
 * order they happened. Views are keyed by <em>listing</em> on the topic, so two
 * listings viewed a second apart can be delivered in either order. The trail is
 * therefore a sorted set scored by the view time, which is right regardless of
 * delivery order and makes a redelivered view a no-op.
 *
 * <p>Anonymous trails are kept for a day only: the key is a hash of the client
 * address, which changes with the network, so a longer life would mostly keep
 * trails nobody can reach any more.
 */
@Service
public class RecentlyViewedService {

    private static final Logger log = LoggerFactory.getLogger(RecentlyViewedService.class);

    private static final String KEY_PREFIX = "nivas:recent:";
    static final long MAX_ENTRIES = 20;
    private static final Duration USER_TTL = Duration.ofDays(30);
    private static final Duration ANONYMOUS_TTL = Duration.ofDays(1);

    private final StringRedisTemplate redis;
    private final RedisScript<Long> recordScript;

    public RecentlyViewedService(StringRedisTemplate redis) {
        this.redis = redis;
        this.recordScript = RedisScript.of(new ClassPathResource("redis/recently-viewed-record.lua"), Long.class);
    }

    /** Signed-in viewer, from the event's {@code viewerUserId}. */
    public void recordForUser(UUID userId, UUID propertyId, Instant viewedAt) {
        record(userKey(userId), propertyId, viewedAt, USER_TTL);
    }

    /** Anonymous viewer, from the event's {@code viewerKey}. */
    public void recordForAnonymous(String viewerKey, UUID propertyId, Instant viewedAt) {
        if (viewerKey != null && !viewerKey.isBlank()) {
            record(anonymousKey(viewerKey), propertyId, viewedAt, ANONYMOUS_TTL);
        }
    }

    private void record(String key, UUID propertyId, Instant viewedAt, Duration ttl) {
        long at = (viewedAt == null ? Instant.now() : viewedAt).toEpochMilli();
        redis.execute(recordScript, List.of(key), propertyId.toString(), Long.toString(at),
                Long.toString(MAX_ENTRIES), Long.toString(ttl.toSeconds()));
    }

    /** Most recent first. */
    public List<UUID> recentForUser(UUID userId, int limit) {
        return recent(userKey(userId), limit);
    }

    public List<UUID> recentForAnonymous(String viewerKey, int limit) {
        return viewerKey == null || viewerKey.isBlank() ? List.of() : recent(anonymousKey(viewerKey), limit);
    }

    private List<UUID> recent(String key, int limit) {
        try {
            Set<String> ids = redis.opsForZSet().reverseRange(key, 0, Math.max(0, limit - 1));
            if (ids == null) {
                return List.of();
            }
            return ids.stream().map(UUID::fromString).toList();

        } catch (RuntimeException ex) {
            // A convenience rail is never worth failing the page for.
            log.debug("Could not read recent views for {}", key, ex);
            return List.of();
        }
    }

    public void clearForUser(UUID userId) {
        redis.delete(userKey(userId));
    }

    private static String userKey(UUID userId) {
        return KEY_PREFIX + "u:" + userId;
    }

    private static String anonymousKey(String viewerKey) {
        return KEY_PREFIX + "anon:" + viewerKey;
    }
}
