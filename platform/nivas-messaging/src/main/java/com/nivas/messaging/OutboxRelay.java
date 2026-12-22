package com.nivas.messaging;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.Period;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Drains the outbox into Kafka.
 *
 * <p>Delivery is at-least-once: an event can be published and then fail to be
 * marked, in which case it is republished on the next tick. Consumers tolerate
 * that through the inbox or through versioned upserts.
 *
 * <p>The publish happens while the claiming transaction still holds its row
 * locks. That is deliberate — releasing the lock first would let a second
 * instance claim and republish the same row — and it is why the batch is kept
 * small and the send has a hard timeout. {@code FOR UPDATE SKIP LOCKED} lets every
 * instance of a service run the relay at once without coordination.
 */
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private static final int BATCH_SIZE = 100;
    private static final int MAX_ATTEMPTS = 5;
    private static final Duration SEND_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration RETENTION = Duration.ofDays(7);
    /** The privacy policy's limit: a parked event can carry a name, a phone number or a message. */
    private static final Period FAILED_RETENTION = Period.ofMonths(24);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final KafkaTemplate<String, String> kafka;
    private final Counter published;
    private final Counter failed;

    public OutboxRelay(JdbcTemplate jdbc, TransactionTemplate tx, KafkaTemplate<String, String> kafka,
            MeterRegistry meters) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.kafka = kafka;
        this.published = Counter.builder("nivas.outbox.published")
                .description("Outbox events published to Kafka").register(meters);
        this.failed = Counter.builder("nivas.outbox.failed")
                .description("Outbox publish attempts that threw").register(meters);
        // The number worth alerting on: near zero when healthy, climbing at once
        // when Kafka is unreachable.
        meters.gauge("nivas.outbox.backlog", jdbc, j -> {
            Long count = j.queryForObject("SELECT count(*) FROM outbox_events WHERE status = 'PENDING'", Long.class);
            return count == null ? 0 : count;
        });
    }

    @Scheduled(fixedDelayString = "${nivas.outbox.poll-interval:1000}")
    public void drain() {
        tx.executeWithoutResult(status -> drainBatch());
    }

    /** @return how many events were published; visible for tests */
    int drainBatch() {
        List<Row> batch = jdbc.query("""
                SELECT id, topic, aggregate_id, payload::text AS payload, attempts
                FROM outbox_events
                WHERE status = 'PENDING'
                ORDER BY id
                LIMIT ?
                FOR UPDATE SKIP LOCKED
                """, (rs, i) -> new Row(rs.getLong("id"), rs.getString("topic"), rs.getString("aggregate_id"),
                rs.getString("payload"), rs.getInt("attempts")), BATCH_SIZE);

        int sent = 0;
        for (Row row : batch) {
            try {
                // Keyed by aggregate id: every event for one listing lands on one
                // partition, so its consumers see them in order.
                kafka.send(row.topic(), row.aggregateId(), row.payload())
                        .get(SEND_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                jdbc.update("UPDATE outbox_events SET status = 'PUBLISHED', published_at = now() WHERE id = ?",
                        row.id());
                published.increment();
                sent++;
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                log.warn("Outbox drain interrupted; leaving event {} pending", row.id());
                return sent;
            } catch (Exception ex) {
                failed.increment();
                int attempts = row.attempts() + 1;
                String status = attempts >= MAX_ATTEMPTS ? "FAILED" : "PENDING";
                jdbc.update("UPDATE outbox_events SET attempts = ?, status = ?, last_error = ? WHERE id = ?",
                        attempts, status, truncate(ex.toString()), row.id());
                if ("FAILED".equals(status)) {
                    log.error("Outbox event {} exhausted {} attempts and was parked as FAILED",
                            row.id(), MAX_ATTEMPTS, ex);
                } else {
                    log.warn("Outbox event {} failed on attempt {}; will retry", row.id(), attempts, ex);
                }
                // Stop here rather than skipping ahead: publishing a later event
                // for the same aggregate before this one would break ordering.
                return sent;
            }
        }
        return sent;
    }

    /** Trims the published backlog so the table and its indexes stay small. */
    @Scheduled(cron = "${nivas.outbox.cleanup-cron:0 15 3 * * *}")
    public void purgePublished() {
        int deleted = jdbc.update("DELETE FROM outbox_events WHERE status = 'PUBLISHED' AND published_at < ?",
                Timestamp.from(Instant.now().minus(RETENTION)));
        if (deleted > 0) {
            log.info("Purged {} published outbox events older than {} days", deleted, RETENTION.toDays());
        }
    }

    /** Drops events parked as FAILED that nobody replayed; PENDING ones are never dropped. */
    @Scheduled(cron = "${nivas.outbox.cleanup-cron:0 15 3 * * *}")
    public void purgeFailed() {
        int deleted = jdbc.update("DELETE FROM outbox_events WHERE status = 'FAILED' AND created_at < ?",
                Timestamp.from(Instant.now().atZone(ZoneOffset.UTC).minus(FAILED_RETENTION).toInstant()));
        if (deleted > 0) {
            log.warn("Purged {} outbox events that were never published, parked over {} months ago", deleted,
                    FAILED_RETENTION.toTotalMonths());
        }
    }

    private static String truncate(String value) {
        return value.length() <= 2000 ? value : value.substring(0, 2000);
    }

    private record Row(long id, String topic, String aggregateId, String payload, int attempts) {
    }
}
