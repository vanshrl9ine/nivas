package com.nivas.savedsearch;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.nivas.config.EngagementProperties;

/**
 * The two Redis-held limits on alerting.
 *
 * <ul>
 *   <li><b>Already told.</b> Per saved search, the listings its owner has been
 *       alerted about. Instant alerts and the scheduled sweep both send for
 *       INSTANT searches, and this set is what stops a listing announced
 *       instantly from turning up again in the next digest.</li>
 *   <li><b>Daily cap.</b> Per user, alerts sent today across all their saved
 *       searches. Ten good alerts a day are useful; the eleventh is the one that
 *       gets the app's notifications turned off.</li>
 * </ul>
 *
 * <p>Redis, not Postgres: both are short-lived counters on the alert path, and
 * losing them in a Redis failover costs at worst one duplicate alert. Every
 * method throws on a Redis failure, and both callers treat that as "do not send
 * now" — the scheduled sweep will try again — never as "send anyway".
 *
 * <p>Both limits are taken <em>before</em> the notification is recorded, and
 * given back if the transaction that records it rolls back, so a failed send
 * neither burns the user's allowance nor marks a listing as announced.
 */
@Component
public class AlertQuota {

    private static final String ALERTED_PREFIX = "nivas:alerted:";
    private static final String DAILY_PREFIX = "nivas:alerts:daily:";

    /** Longer than the weekly interval, so a weekly digest never repeats an instant alert. */
    private static final Duration ALERTED_TTL = Duration.ofDays(8);
    private static final Duration DAILY_TTL = Duration.ofDays(2);

    private final StringRedisTemplate redis;
    private final EngagementProperties properties;
    private final Clock clock;

    public AlertQuota(StringRedisTemplate redis, EngagementProperties properties, Clock clock) {
        this.redis = redis;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * Marks listings as announced for this search.
     *
     * @return the ones that were not already — the only ones worth sending
     */
    public List<UUID> claim(UUID savedSearchId, Collection<UUID> listingIds) {
        String key = ALERTED_PREFIX + savedSearchId;
        List<UUID> fresh = new ArrayList<>();
        for (UUID id : listingIds) {
            Long added = redis.opsForSet().add(key, id.toString());
            if (added != null && added > 0) {
                fresh.add(id);
            }
        }
        if (!fresh.isEmpty()) {
            redis.expire(key, ALERTED_TTL);
        }
        return fresh;
    }

    public void unclaim(UUID savedSearchId, Collection<UUID> listingIds) {
        if (!listingIds.isEmpty()) {
            redis.opsForSet().remove(ALERTED_PREFIX + savedSearchId,
                    listingIds.stream().map(UUID::toString).toArray());
        }
    }

    /** Takes one alert from today's allowance; false (and nothing taken) when it is spent. */
    public boolean tryConsumeDaily(UUID userId) {
        String key = dailyKey(userId);
        Long count = redis.opsForValue().increment(key);
        if (count != null && count == 1) {
            redis.expire(key, DAILY_TTL);
        }
        if (count == null || count > properties.maxAlertsPerUserPerDay()) {
            redis.opsForValue().decrement(key);
            return false;
        }
        return true;
    }

    public void refundDaily(UUID userId) {
        redis.opsForValue().decrement(dailyKey(userId));
    }

    /**
     * Gives back what was taken for this alert if the surrounding transaction
     * rolls back. Best effort: if Redis is down at that moment too, the cost is
     * one listing never re-announced and one alert less allowance today.
     */
    public void releaseOnRollback(UUID savedSearchId, UUID userId, Collection<UUID> claimed) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        List<UUID> ids = List.copyOf(claimed);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status != STATUS_COMMITTED) {
                    try {
                        unclaim(savedSearchId, ids);
                        refundDaily(userId);
                    } catch (RuntimeException ignored) {
                        // See the method comment: acceptable loss.
                    }
                }
            }
        });
    }

    /** Days are UTC days. The cap is about volume, not about the user's midnight. */
    private String dailyKey(UUID userId) {
        return DAILY_PREFIX + userId + ":" + LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
    }
}
