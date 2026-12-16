package com.nivas.indexing;

import java.time.Duration;
import java.util.Optional;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Which index, if any, is being rebuilt right now.
 *
 * <p>Kept in Redis rather than in memory because the rebuild runs on one
 * instance while every instance's indexer has to dual-write into the new index.
 * The key expires on its own, so a rebuild that crashes cannot leave writers
 * dual-writing forever.
 */
@Component
public class RebuildState {

    static final String KEY = "search:index:building";
    static final Duration MAX_REBUILD = Duration.ofHours(2);

    private final StringRedisTemplate redis;

    public RebuildState(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public Optional<String> buildingIndex() {
        return Optional.ofNullable(redis.opsForValue().get(KEY));
    }

    /** @return false when another rebuild already holds the marker */
    boolean begin(String index) {
        return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(KEY, index, MAX_REBUILD));
    }

    void end() {
        redis.delete(KEY);
    }
}
