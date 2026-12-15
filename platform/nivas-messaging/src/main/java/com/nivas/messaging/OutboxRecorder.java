package com.nivas.messaging;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.contracts.events.EventEnvelope;

/**
 * Appends events to the outbox from inside the caller's transaction.
 *
 * <p>{@link Propagation#MANDATORY} is the safety rail: recording an event outside
 * a transaction would commit it independently of the change it describes, which
 * is precisely the dual-write problem the outbox exists to prevent. Calling this
 * without an active transaction is a programming error and fails immediately.
 *
 * <p>JdbcTemplate joins the JPA transaction (the transaction manager exposes its
 * connection), so the row and the aggregate change share one commit.
 */
public class OutboxRecorder {

    private final JdbcTemplate jdbc;
    private final EventCodec codec;

    public OutboxRecorder(JdbcTemplate jdbc, EventCodec codec) {
        this.jdbc = jdbc;
        this.codec = codec;
    }

    /**
     * @param topic            one of {@link com.nivas.contracts.events.Topics}
     * @param type             one of {@link com.nivas.contracts.events.EventTypes}
     * @param aggregateId      becomes the Kafka key, so events for one aggregate
     *                         stay on one partition and in order
     * @param aggregateVersion the committed version, or 0 if there is none
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public EventEnvelope record(String topic, String type, String aggregateId, long aggregateVersion,
            Object payload) {
        EventEnvelope envelope = codec.envelope(type, aggregateId, aggregateVersion, payload);
        jdbc.update("""
                INSERT INTO outbox_events (event_id, topic, event_type, aggregate_id, payload)
                VALUES (?, ?, ?, ?, ?::jsonb)
                """, envelope.eventId(), topic, type, aggregateId, codec.write(envelope));
        return envelope;
    }
}
