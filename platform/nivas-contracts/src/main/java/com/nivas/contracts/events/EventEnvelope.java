package com.nivas.contracts.events;

import java.time.Instant;
import java.util.UUID;

import tools.jackson.databind.JsonNode;

/**
 * The wire format of every event.
 *
 * <p>The envelope is what lets consumers be generic: {@code eventId} is the
 * de-duplication key for the inbox, {@code type} picks the handler, and
 * {@code aggregateVersion} lets a projection refuse to go backwards without
 * understanding the payload at all.
 *
 * <p>The payload stays a {@link JsonNode} on purpose. A consumer binds only the
 * fields it reads, so a producer adding a field is never a breaking change.
 *
 * @param eventId          unique per event; redelivery of the same event keeps it
 * @param type             e.g. {@code listing.changed}; see {@link EventTypes}
 * @param aggregateId      the entity this is about; also the Kafka key
 * @param aggregateVersion monotonically increasing per aggregate, or 0 if the
 *                         producer has no version for it
 * @param occurredAt       when the change committed at the producer
 * @param producer         the service that wrote it, for debugging
 */
public record EventEnvelope(
        UUID eventId,
        String type,
        String aggregateId,
        long aggregateVersion,
        Instant occurredAt,
        String producer,
        JsonNode payload) {
}
