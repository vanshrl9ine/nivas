package com.nivas.notification.delivery;

import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.nivas.contracts.events.UserChanged;

/** Replica of users' contact details, fed by nivas.user.v1. */
@Repository
public class RecipientContacts {

    public record Contact(UUID userId, String email, String phone, boolean enabled) {
    }

    private final JdbcClient jdbc;

    public RecipientContacts(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Applies the change unless a newer version is already stored. */
    public void apply(UserChanged user, long version) {
        jdbc.sql("""
                INSERT INTO recipient_contacts (user_id, email, phone, full_name, enabled, deleted, version, updated_at)
                VALUES (:userId, :email, :phone, :fullName, :enabled, :deleted, :version, now())
                ON CONFLICT (user_id) DO UPDATE SET
                    email = EXCLUDED.email, phone = EXCLUDED.phone, full_name = EXCLUDED.full_name,
                    enabled = EXCLUDED.enabled,
                    -- Deleting an account is final.
                    deleted = recipient_contacts.deleted OR EXCLUDED.deleted,
                    version = EXCLUDED.version, updated_at = now()
                -- <= rather than <: producers without a version send 0 every
                -- time, and then the latest delivery should win.
                WHERE recipient_contacts.version <= EXCLUDED.version
                """)
                .param("userId", user.userId())
                .param("email", user.email())
                .param("phone", user.phone())
                .param("fullName", user.fullName())
                .param("enabled", user.enabled())
                .param("deleted", user.deleted())
                .param("version", version)
                .update();
    }

    public Optional<Contact> find(UUID userId) {
        return jdbc.sql("SELECT user_id, email, phone, enabled FROM recipient_contacts WHERE user_id = :id")
                .param("id", userId)
                .query((rs, rowNum) -> new Contact(rs.getObject("user_id", UUID.class), rs.getString("email"),
                        rs.getString("phone"), rs.getBoolean("enabled")))
                .optional();
    }
}
