package com.nivas.billing;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.billing.domain.PaymentEvent;

/**
 * Records incoming webhooks.
 *
 * <p>The idempotency guarantee is the unique index on {@code (gateway,
 * event_id)} over verified deliveries. A verified event is claimed in the
 * caller's own transaction with {@code INSERT … ON CONFLICT DO NOTHING}, which
 * never aborts the transaction the way a caught unique violation would: a
 * redelivery that finds the id taken is a quiet replay. Because the claim
 * commits or rolls back with what the event did, an apply that fails (an
 * optimistic-lock clash with expiry or cancel, an outbox error) releases the
 * claim, and the provider's redelivery is processed rather than taken for a
 * replay (review B2-W2-2). Two concurrent deliveries of one event serialise on
 * the index: the second waits for the first to commit and then sees a replay,
 * or, if the first rolled back, claims it itself.
 *
 * <p>Only a rejected (unverified) delivery is written in its own transaction,
 * so the record of it survives whatever the caller does next.
 */
@Component
public class PaymentEventRecorder {

    private static final Logger log = LoggerFactory.getLogger(PaymentEventRecorder.class);

    private final PaymentEventRepository eventRepository;
    private final JdbcClient jdbc;

    public PaymentEventRecorder(PaymentEventRepository eventRepository, JdbcClient jdbc) {
        this.eventRepository = eventRepository;
        this.jdbc = jdbc;
    }

    /**
     * Records a delivery whose signature did not verify, as hashes only
     * (BE2-08): the body's SHA-256 and length and the signature header's
     * SHA-256. Nobody can vouch for its content, so none of it is kept: a
     * forged body may carry anything. It does not reserve an event id either,
     * so the genuine delivery is never taken for a replay (API-3).
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordRejected(String gateway, String rawBody, String signatureHeader) {
        byte[] body = rawBody == null ? new byte[0] : rawBody.getBytes(StandardCharsets.UTF_8);
        String bodyHash = sha256(body);
        String payload = "{\"bodySha256\":\"" + bodyHash + "\",\"bodyBytes\":" + body.length
                + ",\"signatureSha256\":" + (signatureHeader == null ? "null"
                        : "\"" + sha256(signatureHeader.getBytes(StandardCharsets.UTF_8)) + "\"") + "}";
        PaymentEvent event = new PaymentEvent(gateway, "rejected:" + bodyHash, "rejected", payload, false);
        event.markFailed("Signature verification failed");
        eventRepository.save(event);
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /**
     * Claims a verified delivery, in the caller's transaction.
     *
     * @return the stored event, or empty when a verified delivery of this
     *         event has already been claimed (and committed)
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<PaymentEvent> recordIfNew(String gateway, String eventId, String eventType,
            String rawBody) {
        Optional<Long> id = jdbc.sql("""
                INSERT INTO payment_events (gateway, event_id, event_type, payload, signature_valid)
                VALUES (:gateway, :eventId, :eventType, CAST(:payload AS jsonb), true)
                ON CONFLICT (gateway, event_id) WHERE signature_valid DO NOTHING
                RETURNING id
                """)
                .param("gateway", gateway)
                .param("eventId", eventId)
                .param("eventType", eventType)
                .param("payload", rawBody)
                .query(Long.class)
                .optional();
        if (id.isEmpty()) {
            log.debug("Webhook {} was already claimed; treating as a replay", eventId);
            return Optional.empty();
        }
        return eventRepository.findById(id.get());
    }

    /** Updates an event after the caller has decided what happened to it, in the caller's transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void save(PaymentEvent event) {
        eventRepository.save(event);
    }
}
