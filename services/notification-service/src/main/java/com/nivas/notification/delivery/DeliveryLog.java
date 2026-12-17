package com.nivas.notification.delivery;

import java.sql.Types;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.nivas.notification.NotificationChannel;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * {@code notification_deliveries}: the delivery log and the retry queue in one
 * table.
 *
 * <p>Every state change is a single conditional UPDATE, so two workers (the
 * immediate attempt and the retry job, or two pods) can never both claim, and
 * so both send, the same delivery.
 */
@Repository
public class DeliveryLog {

    private static final TypeReference<Map<String, String>> PARAMS = new TypeReference<>() {
    };

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public DeliveryLog(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /**
     * Records a request, unless one with the same dedupe key already exists.
     *
     * @return the new delivery's id, or empty for a duplicate
     */
    public Optional<UUID> enqueue(String dedupeKey, String template, NotificationChannel channel, UUID recipientId,
            String address, Map<String, String> params, UUID sourceEventId) {
        return jdbc.sql("""
                INSERT INTO notification_deliveries (dedupe_key, template, channel, recipient_id, address, params,
                        status, next_attempt_at, source_event_id)
                VALUES (:dedupeKey, :template, :channel, :recipientId, :address, CAST(:params AS jsonb),
                        'QUEUED', now(), :sourceEventId)
                ON CONFLICT (dedupe_key) DO NOTHING
                RETURNING id
                """)
                .param("dedupeKey", dedupeKey)
                .param("template", template)
                .param("channel", channel.name())
                .param("recipientId", recipientId)
                .param("address", address)
                .param("params", new SqlParameterValue(Types.VARCHAR,
                        params == null ? null : json.writeValueAsString(params)))
                .param("sourceEventId", sourceEventId)
                .query(UUID.class)
                .optional();
    }

    /**
     * Records a request the recipient's preferences turned off (BE3-17): kept,
     * without its parameters, so the log says why nothing went out; never sent.
     *
     * @return the new row's id, or empty for a duplicate
     */
    public Optional<UUID> enqueueSkipped(String dedupeKey, String template, NotificationChannel channel,
            UUID recipientId, UUID sourceEventId) {
        return jdbc.sql("""
                INSERT INTO notification_deliveries (dedupe_key, template, channel, recipient_id, status,
                        last_error, next_attempt_at, source_event_id)
                VALUES (:dedupeKey, :template, :channel, :recipientId, 'SKIPPED',
                        'Turned off in the recipient''s notification preferences', NULL, :sourceEventId)
                ON CONFLICT (dedupe_key) DO NOTHING
                RETURNING id
                """)
                .param("dedupeKey", dedupeKey)
                .param("template", template)
                .param("channel", channel.name())
                .param("recipientId", recipientId)
                .param("sourceEventId", sourceEventId)
                .query(UUID.class)
                .optional();
    }

    /**
     * Records a request that the caller sends itself, right now (a synchronous
     * OTP SMS): already claimed for its one attempt, and never due for the
     * retry job, which only looks at rows with a {@code next_attempt_at}.
     *
     * @return the new delivery's id, or empty when the dedupe key was seen before
     */
    public Optional<UUID> enqueueClaimed(String dedupeKey, String template, NotificationChannel channel,
            String address, Map<String, String> params) {
        return jdbc.sql("""
                INSERT INTO notification_deliveries (dedupe_key, template, channel, address, params, status,
                        attempts, next_attempt_at)
                VALUES (:dedupeKey, :template, :channel, :address, CAST(:params AS jsonb), 'QUEUED', 1, NULL)
                ON CONFLICT (dedupe_key) DO NOTHING
                RETURNING id
                """)
                .param("dedupeKey", dedupeKey)
                .param("template", template)
                .param("channel", channel.name())
                .param("address", address)
                .param("params", new SqlParameterValue(Types.VARCHAR,
                        params == null ? null : json.writeValueAsString(params)))
                .query(UUID.class)
                .optional();
    }

    /** What the provider answered when it took the message. */
    public void recordProviderAccepted(UUID id, String providerMessageId, String providerStatus) {
        jdbc.sql("""
                UPDATE notification_deliveries
                SET provider_message_id = :messageId, provider_status = :status, provider_status_at = now(),
                    updated_at = now()
                WHERE id = :id
                """)
                .param("id", id)
                .param("messageId", truncate(providerMessageId, 100))
                .param("status", truncate(providerStatus, 32))
                .update();
    }

    /**
     * A later status from the provider's delivery callback.
     *
     * @return whether a delivery with this id exists
     */
    public boolean recordProviderStatus(UUID id, String providerStatus) {
        return jdbc.sql("""
                UPDATE notification_deliveries
                SET provider_status = :status, provider_status_at = now(), updated_at = now()
                WHERE id = :id
                """)
                .param("id", id)
                .param("status", truncate(providerStatus, 32))
                .update() == 1;
    }

    /**
     * A later status from a provider that names its own message id (the
     * WhatsApp webhook), for a delivery on {@code channel} only.
     *
     * @return whether a delivery with this message id exists
     */
    public boolean recordProviderStatus(NotificationChannel channel, String providerMessageId, String providerStatus) {
        return jdbc.sql("""
                UPDATE notification_deliveries
                SET provider_status = :status, provider_status_at = now(), updated_at = now()
                WHERE provider_message_id = :messageId AND channel = :channel
                """)
                .param("messageId", truncate(providerMessageId, 100))
                .param("channel", channel.name())
                .param("status", truncate(providerStatus, 32))
                .update() > 0;
    }

    private static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }

    /**
     * Claims a delivery for one attempt: counts the attempt and pushes
     * {@code next_attempt_at} out by {@code lease}, all in one statement. If the
     * worker dies mid-send, the delivery becomes due again when the lease runs
     * out instead of staying QUEUED forever.
     *
     * @return empty when it is not due, already final, or claimed by someone else
     */
    public Optional<Delivery> claim(UUID id, int maxAttempts, Duration lease) {
        return jdbc.sql("""
                UPDATE notification_deliveries
                SET attempts = attempts + 1,
                    next_attempt_at = now() + make_interval(secs => :leaseSeconds),
                    updated_at = now()
                WHERE id = :id
                  AND status IN ('QUEUED', 'FAILED')
                  AND attempts < :maxAttempts
                  AND next_attempt_at IS NOT NULL
                  AND next_attempt_at <= now()
                RETURNING id, dedupe_key, template, channel, recipient_id, address, params::text AS params, attempts,
                          created_at
                """)
                .param("id", id)
                .param("maxAttempts", maxAttempts)
                .param("leaseSeconds", (double) lease.toSeconds())
                .query((rs, rowNum) -> new Delivery(
                        rs.getObject("id", UUID.class),
                        rs.getString("dedupe_key"),
                        rs.getString("template"),
                        NotificationChannel.valueOf(rs.getString("channel")),
                        rs.getObject("recipient_id", UUID.class),
                        rs.getString("address"),
                        readParams(rs.getString("params")),
                        rs.getInt("attempts"),
                        rs.getTimestamp("created_at").toInstant()))
                .optional();
    }

    public void markSent(UUID id, boolean clearParams) {
        jdbc.sql("""
                UPDATE notification_deliveries
                SET status = 'SENT', sent_at = now(), next_attempt_at = NULL, last_error = NULL,
                    params = CASE WHEN :clearParams THEN NULL ELSE params END, updated_at = now()
                WHERE id = :id
                """)
                .param("id", id)
                .param("clearParams", clearParams)
                .update();
    }

    /**
     * @param retryIn null when this failure is final; the parameters are then
     *                cleared too if they are sensitive
     */
    public void markFailed(UUID id, String error, Duration retryIn, boolean clearParamsIfFinal) {
        boolean last = retryIn == null;
        jdbc.sql("""
                UPDATE notification_deliveries
                SET status = 'FAILED', last_error = :error,
                    next_attempt_at = CASE WHEN :last THEN NULL ELSE now() + make_interval(secs => :retrySeconds) END,
                    params = CASE WHEN :last AND :clearParams THEN NULL ELSE params END,
                    updated_at = now()
                WHERE id = :id
                """)
                .param("id", id)
                .param("error", error)
                .param("last", last)
                .param("retrySeconds", last ? 0.0 : (double) retryIn.toSeconds())
                .param("clearParams", clearParamsIfFinal)
                .update();
    }

    /** Gives up on a delivery whose retries are used up; its secrets go with it. */
    public void markDead(UUID id, String error, boolean clearParams) {
        jdbc.sql("""
                UPDATE notification_deliveries
                SET status = 'DEAD', last_error = :error, next_attempt_at = NULL,
                    params = CASE WHEN :clearParams THEN NULL ELSE params END, updated_at = now()
                WHERE id = :id
                """)
                .param("id", id)
                .param("error", error)
                .param("clearParams", clearParams)
                .update();
    }

    /** Deliveries whose next attempt is due, oldest first. */
    public List<UUID> due(int maxAttempts, int limit) {
        return jdbc.sql("""
                SELECT id FROM notification_deliveries
                WHERE status IN ('QUEUED', 'FAILED') AND next_attempt_at IS NOT NULL
                  AND next_attempt_at <= now() AND attempts < :maxAttempts
                ORDER BY next_attempt_at
                LIMIT :limit
                """)
                .param("maxAttempts", maxAttempts)
                .param("limit", limit)
                .query(UUID.class)
                .list();
    }

    private Map<String, String> readParams(String value) {
        return value == null ? Map.of() : json.readValue(value, PARAMS);
    }
}
