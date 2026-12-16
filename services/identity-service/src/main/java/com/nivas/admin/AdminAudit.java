package com.nivas.admin;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Append-only record of changes to accounts' standing ({@code admin_audit}).
 * Accounts appear by id only; no email or phone is ever written here.
 */
@Repository
public class AdminAudit {

    /** Actions written by the bootstrap. Admin actions (deactivate, relabel) add their own. */
    public static final String ADMIN_GRANTED = "ADMIN_GRANTED";
    public static final String ADMIN_REVOKED = "ADMIN_REVOKED";

    /** The {@code reason} on every bootstrap row: where the decision came from. */
    public static final String BOOTSTRAP_REASON = "NIVAS_ADMIN_EMAILS";

    /** One row of the audit, as the bootstrap reads it back. */
    public record Entry(String action, String previousValue, String newValue) {
    }

    private final JdbcTemplate jdbc;

    public AdminAudit(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** A change made by identity-service itself rather than by a person. */
    public void recordSystem(String action, UUID targetUserId, String previousValue, String newValue,
            String reason) {
        jdbc.update("""
                INSERT INTO admin_audit (actor_type, action, target_user_id, previous_value, new_value, reason)
                VALUES ('SYSTEM', ?, ?, ?, ?, ?)
                """, action, targetUserId, previousValue, newValue, reason);
    }

    /** The newest bootstrap grant or revocation for the account, if there ever was one. */
    public Optional<Entry> lastBootstrapChange(UUID targetUserId) {
        List<Entry> rows = jdbc.query("""
                SELECT action, previous_value, new_value FROM admin_audit
                WHERE target_user_id = ? AND actor_type = 'SYSTEM' AND action IN (?, ?)
                ORDER BY id DESC LIMIT 1
                """, (rs, i) -> new Entry(rs.getString(1), rs.getString(2), rs.getString(3)),
                targetUserId, ADMIN_GRANTED, ADMIN_REVOKED);
        return rows.stream().findFirst();
    }
}
