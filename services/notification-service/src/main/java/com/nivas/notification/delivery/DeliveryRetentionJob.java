package com.nivas.notification.delivery;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.Period;
import java.time.ZoneOffset;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Deletes deliveries older than {@code nivas.notification.retention}, whatever
 * their state, and with each its in-app item (ON DELETE CASCADE). Both can hold
 * a buyer's name, phone number and message, which the privacy policy says are
 * kept for up to 24 months.
 *
 * <p>The dedupe key goes too, which cannot send a message twice: a redelivered
 * request is still refused by its event id in {@code inbox_events}, and every
 * producer records that it has asked before it asks, so none asks again for
 * something this old. A delivery still waiting for a retry is dropped unsent.
 *
 * <p>Safe on every pod at once: each batch is one statement that takes its rows
 * with {@code SKIP LOCKED}.
 */
@Component
public class DeliveryRetentionJob {

    static final int BATCH_SIZE = 500;

    private static final Logger log = LoggerFactory.getLogger(DeliveryRetentionJob.class);

    private final JdbcClient jdbc;
    private final Clock clock;
    private final Period retention;

    public DeliveryRetentionJob(JdbcClient jdbc, Clock clock,
            @Value("${nivas.notification.retention:P24M}") Period retention) {
        // Zero or less would delete every delivery, and with it the de-duplication.
        if (retention.isZero() || retention.isNegative()) {
            throw new IllegalArgumentException("nivas.notification.retention must be positive, not " + retention);
        }
        this.jdbc = jdbc;
        this.clock = clock;
        this.retention = retention;
    }

    @Scheduled(cron = "${nivas.notification.retention-cron:0 50 3 * * *}", zone = "Asia/Kolkata")
    public void run() {
        Instant cutoff = clock.instant().atZone(ZoneOffset.UTC).minus(retention).toInstant();
        int total = 0;
        int deleted;
        do {
            deleted = deleteBatch(cutoff);
            total += deleted;
        } while (deleted == BATCH_SIZE);
        if (total > 0) {
            log.info("Deleted {} notification deliveries from before {}", total, cutoff);
        }
    }

    private int deleteBatch(Instant cutoff) {
        return jdbc.sql("""
                DELETE FROM notification_deliveries WHERE id = ANY (ARRAY(
                    SELECT id FROM notification_deliveries WHERE created_at < :cutoff
                    ORDER BY created_at
                    LIMIT :limit
                    FOR UPDATE SKIP LOCKED))
                """)
                .param("cutoff", Timestamp.from(cutoff))
                .param("limit", BATCH_SIZE)
                .update();
    }
}
