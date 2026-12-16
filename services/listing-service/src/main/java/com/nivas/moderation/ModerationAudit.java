package com.nivas.moderation;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** {@code moderation_audit}: who did what to a listing, and why. */
@Repository
public class ModerationAudit {

    public enum Action {
        ACKNOWLEDGE, TAKEDOWN, RESTORE, DISMISS
    }

    public record Entry(Instant at, UUID adminId, Action action, String reasonCode, String note) {
    }

    private final JdbcTemplate jdbc;

    public ModerationAudit(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Must run in the action's own transaction: no action without its audit row. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void record(UUID propertyId, UUID adminId, Action action, String reasonCode, String note, Instant at) {
        jdbc.update("""
                INSERT INTO moderation_audit (property_id, admin_id, action, reason_code, note, at)
                VALUES (?, ?, ?, ?, ?, ?)
                """, propertyId, adminId, action.name(), reasonCode, note, Timestamp.from(at));
    }

    public List<Entry> of(UUID propertyId, int offset, int size) {
        return jdbc.query("""
                SELECT at, admin_id, action, reason_code, note FROM moderation_audit
                WHERE property_id = ? ORDER BY at, id OFFSET ? LIMIT ?
                """, (rs, row) -> new Entry(rs.getTimestamp("at").toInstant(), rs.getObject("admin_id", UUID.class),
                Action.valueOf(rs.getString("action")), rs.getString("reason_code"), rs.getString("note")),
                propertyId, offset, size);
    }
}
