package com.nivas.messaging;

import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Makes an event handler run at most once per event.
 *
 * <p>Call {@link #firstDelivery} at the start of the handler's transaction and
 * skip the work when it returns false. Because the inbox row commits with the
 * handler's own writes, there is no window in which an event is applied but not
 * recorded (double count on redelivery) or recorded but not applied (lost).
 *
 * <p>{@code consumer} is part of the key, so two handlers in one service can each
 * process the same event once.
 */
public class InboxGuard {

    private final JdbcTemplate jdbc;

    public InboxGuard(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean firstDelivery(UUID eventId, String consumer) {
        return jdbc.update("""
                INSERT INTO inbox_events (event_id, consumer) VALUES (?, ?)
                ON CONFLICT DO NOTHING
                """, eventId, consumer) == 1;
    }
}
