package com.nivas.shortlist;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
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
 * <p>A Redis list used as a deque: push on the left, trim from the right. The
 * existing id is removed first, so re-visiting a listing moves it to the front
 * instead of appearing twice.
 */
@Service
public class RecentlyViewedService {

    private static final Logger log = LoggerFactory.getLogger(RecentlyViewedService.class);

    private static final String KEY_PREFIX = "nivas:recent:";
    private static final long MAX_ENTRIES = 20;
    private static final Duration TTL = Duration.ofDays(30);

    private final StringRedisTemplate redis;

    public RecentlyViewedService(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * @param viewerKey the signed-in user's id, or an anonymous client token —
     *                  the feature is useful before anyone signs in, and that is
     *                  when a buyer is least willing to create an account
     */
    public void record(String viewerKey, UUID propertyId) {
        if (viewerKey == null || viewerKey.isBlank()) {
            return;
        }
        try {
            String key = KEY_PREFIX + viewerKey;
            String value = propertyId.toString();

            // Remove-then-push, so a second visit promotes rather than duplicates.
            redis.opsForList().remove(key, 0, value);
            redis.opsForList().leftPush(key, value);
            redis.opsForList().trim(key, 0, MAX_ENTRIES - 1);
            redis.expire(key, TTL);

        } catch (RuntimeException ex) {
            // Never break a page load for a convenience feature.
            log.debug("Could not record a recent view for {}", viewerKey, ex);
        }
    }

    /** Most recent first. */
    public List<UUID> recent(String viewerKey, int limit) {
        if (viewerKey == null || viewerKey.isBlank()) {
            return List.of();
        }
        try {
            List<String> ids = redis.opsForList()
                    .range(KEY_PREFIX + viewerKey, 0, Math.max(0, limit - 1));
            if (ids == null) {
                return List.of();
            }
            return ids.stream().map(UUID::fromString).toList();

        } catch (RuntimeException ex) {
            log.debug("Could not read recent views for {}", viewerKey, ex);
            return List.of();
        }
    }

    public void clear(String viewerKey) {
        if (viewerKey != null && !viewerKey.isBlank()) {
            redis.delete(KEY_PREFIX + viewerKey);
        }
    }
}
