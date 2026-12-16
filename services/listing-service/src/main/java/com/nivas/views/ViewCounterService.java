package com.nivas.views;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.ListingViewed;
import com.nivas.contracts.events.Topics;
import com.nivas.messaging.EventCodec;

/**
 * Counts listing views without touching Postgres on the read path.
 *
 * <p>A detail-page view is the single highest-frequency write in the product. An
 * {@code UPDATE … SET view_count = view_count + 1} per view would put a row lock
 * on the most popular listings and turn reads into writes on the primary. Instead
 * views accumulate in Redis and a scheduled job folds them back into Postgres in
 * batches — see {@link ViewCountFlusher}.
 *
 * <p>Each de-duplicated view is also published to {@code nivas.listing-views.v1}
 * for the services that care about views for their own reasons: search ranks
 * trending listings, analytics charts them for the seller, engagement keeps the
 * viewer's recently-viewed trail. The publish is fire-and-forget — a lost view
 * is harmless, a page that waits on Kafka is not.
 */
@Service
public class ViewCounterService {

    private static final Logger log = LoggerFactory.getLogger(ViewCounterService.class);

    static final String PENDING_VIEWS_KEY = "nivas:views:pending";
    private static final String DEDUPE_KEY_PREFIX = "nivas:views:seen:";

    private static final Duration DEDUPE_WINDOW = Duration.ofMinutes(30);

    private final StringRedisTemplate redis;
    private final KafkaTemplate<String, String> kafka;
    private final EventCodec codec;

    public ViewCounterService(StringRedisTemplate redis, KafkaTemplate<String, String> kafka, EventCodec codec) {
        this.redis = redis;
        this.kafka = kafka;
        this.codec = codec;
    }

    /**
     * Records a view, ignoring repeats from the same viewer within
     * {@link #DEDUPE_WINDOW} so a refresh loop cannot inflate a listing's rank.
     *
     * @param viewerKey a stable per-viewer token (user id, or a hashed client
     *                  fingerprint for anonymous traffic)
     */
    public void recordView(UUID propertyId, UUID ownerId, String city, UUID viewerUserId, String viewerKey) {
        try {
            String dedupeKey = DEDUPE_KEY_PREFIX + propertyId + ":" + viewerKey;
            Boolean firstTime = redis.opsForValue().setIfAbsent(dedupeKey, "1", DEDUPE_WINDOW);
            if (!Boolean.TRUE.equals(firstTime)) {
                return;
            }

            redis.opsForHash().increment(PENDING_VIEWS_KEY, propertyId.toString(), 1L);

            ListingViewed viewed = new ListingViewed(propertyId, ownerId, viewerUserId, viewerKey, city,
                    Instant.now());
            kafka.send(Topics.LISTING_VIEWS, propertyId.toString(),
                    codec.write(codec.envelope(EventTypes.LISTING_VIEWED, propertyId.toString(), 0, viewed)))
                    .whenComplete((result, failure) -> {
                        if (failure != null) {
                            log.debug("Could not publish a view of {}", propertyId, failure);
                        }
                    });

        } catch (RuntimeException ex) {
            // Analytics must never break a page load.
            log.debug("Could not record a view for {}", propertyId, ex);
        }
    }

    /**
     * Atomically takes everything pending and resets the accumulator.
     *
     * <p>{@code RENAME} then read is the important part: reading and deleting
     * separately would drop every view recorded between the two calls.
     *
     * <p>The snapshot is <em>not</em> deleted here. The caller owns it until the
     * counts are durably in Postgres, and calls {@link #discardSnapshot} on
     * success or {@link #restoreSnapshot} on failure. Deleting eagerly would
     * throw the counts away precisely when the database write failed.
     */
    Snapshot drainPendingViews() {
        if (!Boolean.TRUE.equals(redis.hasKey(PENDING_VIEWS_KEY))) {
            return new Snapshot(null, Map.of());
        }

        String snapshotKey = PENDING_VIEWS_KEY + ":flushing:" + UUID.randomUUID();
        redis.rename(PENDING_VIEWS_KEY, snapshotKey);

        Map<Object, Object> raw = redis.opsForHash().entries(snapshotKey);
        Map<UUID, Long> deltas = raw.entrySet().stream().collect(Collectors.toMap(
                entry -> UUID.fromString(String.valueOf(entry.getKey())),
                entry -> Long.parseLong(String.valueOf(entry.getValue()))));

        return new Snapshot(snapshotKey, deltas);
    }

    void discardSnapshot(Snapshot snapshot) {
        if (snapshot.key() != null) {
            redis.delete(snapshot.key());
        }
    }

    /**
     * Folds a failed batch back into the live accumulator so it is retried on the
     * next flush. Views recorded in the meantime are added to, not overwritten.
     */
    void restoreSnapshot(Snapshot snapshot) {
        if (snapshot.key() == null) {
            return;
        }
        try {
            snapshot.deltas().forEach((propertyId, delta) ->
                    redis.opsForHash().increment(PENDING_VIEWS_KEY, propertyId.toString(), delta));
        } catch (RuntimeException ex) {
            log.error("Could not restore {} pending view counts; they are lost", snapshot.deltas().size(), ex);
        } finally {
            redis.delete(snapshot.key());
        }
    }

    record Snapshot(String key, Map<UUID, Long> deltas) {

        boolean isEmpty() {
            return deltas.isEmpty();
        }
    }
}
