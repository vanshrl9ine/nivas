package com.nivas.contact;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** {@code contact_reveals}: one row per (user, listing), moved forward when a reveal counts again. */
@Component
public class ContactReveals {

    private final JdbcClient jdbc;

    public ContactReveals(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** When this user last had a counted reveal of this listing, if after {@code since}. */
    public Optional<Instant> revealedSince(UUID userId, UUID listingId, Instant since) {
        return jdbc.sql("""
                SELECT revealed_at FROM contact_reveals
                 WHERE user_id = :user AND listing_id = :listing AND revealed_at > :since
                """)
                .param("user", userId).param("listing", listingId).param("since", java.sql.Timestamp.from(since))
                .query((rs, rowNum) -> rs.getTimestamp("revealed_at").toInstant())
                .optional();
    }

    /**
     * Records a counted reveal at {@code now}, unless one already counts (after
     * {@code since}). Atomic: of two concurrent first reveals, exactly one wins.
     * A row moved forward keeps nothing of the earlier reveal, not even its date.
     *
     * @return the row id when this call counted the reveal; empty when another already had
     */
    public Optional<UUID> claim(UUID userId, UUID listingId, Instant now, Instant since) {
        return jdbc.sql("""
                INSERT INTO contact_reveals (user_id, listing_id, revealed_at)
                VALUES (:user, :listing, :now)
                ON CONFLICT (user_id, listing_id) DO UPDATE
                   SET revealed_at = EXCLUDED.revealed_at, created_at = EXCLUDED.created_at, lead_id = NULL
                 WHERE contact_reveals.revealed_at <= :since
                RETURNING id
                """)
                .param("user", userId).param("listing", listingId)
                .param("now", java.sql.Timestamp.from(now)).param("since", java.sql.Timestamp.from(since))
                .query(UUID.class)
                .optional();
    }

    public void attachLead(UUID revealId, UUID leadId) {
        jdbc.sql("UPDATE contact_reveals SET lead_id = :lead WHERE id = :id")
                .param("lead", leadId).param("id", revealId).update();
    }

    /**
     * Deletes up to {@code limit} rows whose latest reveal was before {@code cutoff}, oldest first.
     *
     * @return how many were deleted
     */
    public int deleteRevealedBefore(Instant cutoff, int limit) {
        return jdbc.sql("""
                DELETE FROM contact_reveals WHERE id = ANY (ARRAY(
                    SELECT id FROM contact_reveals WHERE revealed_at < :cutoff
                    ORDER BY revealed_at
                    LIMIT :limit
                    FOR UPDATE SKIP LOCKED))
                """)
                .param("cutoff", java.sql.Timestamp.from(cutoff)).param("limit", limit)
                .update();
    }
}
