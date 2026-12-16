package com.nivas.billing;

import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * A per-seller counter that versions entitlement events.
 *
 * <p>An entitlement is not one row: it is whichever subscription is current, or
 * the free tier when none is. So no single row's optimistic-lock version can
 * order the events, and ordering by {@code occurredAt} trusts the clocks of
 * whichever instances wrote them. This counter is bumped in the transaction
 * that records the event; the row lock it takes also serialises two concurrent
 * changes for one seller, so versions are handed out in commit order.
 */
@Component
public class EntitlementVersions {

    private final JdbcClient jdbc;

    public EntitlementVersions(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** @return the next version for this seller, starting at 1 */
    @Transactional(propagation = Propagation.MANDATORY)
    public long next(UUID userId) {
        return jdbc.sql("""
                INSERT INTO entitlement_versions (user_id, version) VALUES (:userId, 1)
                ON CONFLICT (user_id) DO UPDATE SET version = entitlement_versions.version + 1
                RETURNING version
                """)
                .param("userId", userId)
                .query(Long.class)
                .single();
    }
}
