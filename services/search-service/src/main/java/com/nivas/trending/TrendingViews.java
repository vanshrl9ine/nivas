package com.nivas.trending;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.nivas.contracts.events.EventEnvelope;
import com.nivas.contracts.events.ListingViewed;
import com.nivas.contracts.events.Topics;
import com.nivas.messaging.EventCodec;

/**
 * "Trending today", built from listing-service's view events.
 *
 * <p>In the monolith the view counter wrote this sorted set directly. Now the
 * counter publishes {@link ListingViewed} and this consumer keeps the ranking,
 * so listing-service no longer knows that trending exists, and search owns the
 * whole read path (ranking from Redis, content from Elasticsearch).
 *
 * <p>Views are already de-duplicated per viewer at the source. Redelivered
 * events are de-duplicated here by event id with a short-lived marker key: an
 * increment is not idempotent, and Kafka delivers at least once.
 */
@Component
public class TrendingViews {

    static final String KEY_PREFIX = "search:trending:";
    private static final String SEEN_PREFIX = "search:trending:seen:";
    private static final Duration TTL = Duration.ofDays(8);
    private static final Duration SEEN_TTL = Duration.ofDays(2);
    /** The trending window (BE2-25): daily sets are kept {@link #TTL}, longer than this. */
    public static final int WINDOW_DAYS = 7;
    static final String WEEK_PREFIX = "search:trending-7d:";
    private static final Duration WEEK_CACHE = Duration.ofMinutes(1);

    private final StringRedisTemplate redis;
    private final EventCodec codec;

    public TrendingViews(StringRedisTemplate redis, EventCodec codec) {
        this.redis = redis;
        this.codec = codec;
    }

    @KafkaListener(topics = Topics.LISTING_VIEWS, groupId = "search-service.trending")
    public void onView(String message) {
        EventEnvelope event = codec.read(message);
        Boolean first = redis.opsForValue().setIfAbsent(SEEN_PREFIX + event.eventId(), "1", SEEN_TTL);
        if (!Boolean.TRUE.equals(first)) {
            return;
        }
        ListingViewed view = codec.payload(event, ListingViewed.class);
        LocalDate day = view.viewedAt() == null ? LocalDate.now(ZoneOffset.UTC)
                : view.viewedAt().atZone(ZoneOffset.UTC).toLocalDate();
        String key = KEY_PREFIX + day;
        redis.opsForZSet().incrementScore(key, view.listingId().toString(), 1.0);
        redis.expire(key, TTL);
    }

    /** The most-viewed listings today (UTC), highest first. */
    public List<TrendingEntry> trendingToday(int limit) {
        return trendingFor(LocalDate.now(ZoneOffset.UTC), limit);
    }

    public List<TrendingEntry> trendingFor(LocalDate day, int limit) {
        Set<ZSetOperations.TypedTuple<String>> tuples =
                redis.opsForZSet().reverseRangeWithScores(KEY_PREFIX + day, 0, Math.max(0, limit - 1));
        return entries(tuples);
    }

    /**
     * The most-viewed listings over the last {@link #WINDOW_DAYS} days (UTC,
     * today included), highest first: the daily sets summed (BE2-25). The sum
     * is kept for a minute under its own key, so a busy home page does not
     * redo it on every request; any replica may recompute it, harmlessly.
     */
    public List<TrendingEntry> trendingThisWeek(int limit) {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        String summed = WEEK_PREFIX + today;
        if (!Boolean.TRUE.equals(redis.hasKey(summed))) {
            List<String> days = IntStream.range(1, WINDOW_DAYS)
                    .mapToObj(back -> KEY_PREFIX + today.minusDays(back))
                    .toList();
            redis.opsForZSet().unionAndStore(KEY_PREFIX + today, days, summed);
            redis.expire(summed, WEEK_CACHE);
        }
        Set<ZSetOperations.TypedTuple<String>> tuples =
                redis.opsForZSet().reverseRangeWithScores(summed, 0, Math.max(0, limit - 1));
        return entries(tuples);
    }

    private static List<TrendingEntry> entries(Set<ZSetOperations.TypedTuple<String>> tuples) {
        if (tuples == null || tuples.isEmpty()) {
            return List.of();
        }
        return tuples.stream()
                .filter(tuple -> tuple.getValue() != null)
                .map(tuple -> new TrendingEntry(UUID.fromString(tuple.getValue()),
                        tuple.getScore() == null ? 0L : tuple.getScore().longValue()))
                .toList();
    }

    public record TrendingEntry(UUID propertyId, long views) {
    }
}
