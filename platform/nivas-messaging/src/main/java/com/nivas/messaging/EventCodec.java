package com.nivas.messaging;

import java.time.Instant;
import java.util.UUID;

import com.nivas.contracts.events.EventEnvelope;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;

/**
 * Reads and writes {@link EventEnvelope}s.
 *
 * <p>Consumers bind only the payload fields they use, and unknown fields are
 * ignored, so a producer adding a field never breaks a consumer; a field missing
 * from an older producer's event binds as null, or as the primitive's default.
 * The codec pins both rules on its own copy of the application mapper
 * ({@code FAIL_ON_UNKNOWN_PROPERTIES} and {@code FAIL_ON_NULL_FOR_PRIMITIVES}
 * off) rather than trusting whatever the service configured, because every
 * additive change to a contract in {@code nivas-contracts} depends on them.
 * A malformed message raises {@link MalformedEventException}, which the error
 * handler sends straight to the dead-letter topic without retrying: retrying a
 * parse cannot make it succeed.
 */
public class EventCodec {

    private final ObjectMapper objectMapper;
    private final String producer;

    public EventCodec(ObjectMapper objectMapper, String producer) {
        this.objectMapper = tolerant(objectMapper);
        this.producer = producer;
    }

    /** The mapper with the two forward-compatibility rules switched on, keeping every other setting. */
    static ObjectMapper tolerant(ObjectMapper objectMapper) {
        if (!objectMapper.isEnabled(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                && !objectMapper.isEnabled(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)) {
            return objectMapper;
        }
        return objectMapper.rebuild()
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                .build();
    }

    /** The mapper this codec reads and writes with; for tests asserting the tolerance rules. */
    public ObjectMapper objectMapper() {
        return objectMapper;
    }

    public EventEnvelope envelope(String type, String aggregateId, long aggregateVersion, Object payload) {
        return new EventEnvelope(UUID.randomUUID(), type, aggregateId, aggregateVersion, Instant.now(),
                producer, objectMapper.valueToTree(payload));
    }

    public String write(EventEnvelope envelope) {
        try {
            return objectMapper.writeValueAsString(envelope);
        } catch (JacksonException ex) {
            // Failing the caller's transaction is right: an event we cannot write
            // is an update other services would silently never see.
            throw new IllegalStateException("Could not serialise event " + envelope.type(), ex);
        }
    }

    public EventEnvelope read(String json) {
        try {
            EventEnvelope envelope = objectMapper.readValue(json, EventEnvelope.class);
            if (envelope.eventId() == null || envelope.type() == null) {
                throw new MalformedEventException("Envelope without eventId or type", null);
            }
            return envelope;
        } catch (JacksonException ex) {
            throw new MalformedEventException("Unreadable event envelope", ex);
        }
    }

    public <T> T payload(EventEnvelope envelope, Class<T> type) {
        try {
            return objectMapper.treeToValue(envelope.payload(), type);
        } catch (JacksonException ex) {
            throw new MalformedEventException(
                    "Payload of " + envelope.type() + " does not bind to " + type.getSimpleName(), ex);
        }
    }

    public String producer() {
        return producer;
    }

    /** A message that can never be processed, however often it is retried. */
    public static class MalformedEventException extends RuntimeException {
        public MalformedEventException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
