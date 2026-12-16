package com.nivas.users;

import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import com.nivas.contracts.events.UserChanged;
import com.nivas.contracts.identity.Role;

/**
 * The local replica of identity's accounts (ADR 0008, rule 1): enough to decide
 * a contact reveal without a call to identity-service.
 *
 * <p>Holds phone numbers and emails. {@link UserContact#toString()} prints
 * neither, so a stray log line cannot leak them.
 */
@Component
public class UserContacts {

    /** One account as lead-service knows it. */
    public record UserContact(UUID userId, String fullName, String email, String phone, boolean phoneVerified,
            Role role, String agencyName, boolean enabled) {

        /** A phone the account has proved it owns. */
        public boolean hasVerifiedPhone() {
            return phoneVerified && phone != null && !phone.isBlank();
        }

        @Override
        public String toString() {
            return "UserContact[" + userId + ", role=" + role + ", phoneVerified=" + phoneVerified + ", enabled="
                    + enabled + "]";
        }
    }

    private final JdbcClient jdbc;

    public UserContacts(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Applies the change unless a newer version is already held.
     *
     * @return whether the row was written
     */
    public boolean apply(UserChanged user, long version) {
        return jdbc.sql("""
                INSERT INTO user_contacts (user_id, full_name, email, phone, phone_verified, role, agency_name,
                                           enabled, version, updated_at)
                VALUES (:userId, :fullName, :email, :phone, :phoneVerified, :role, :agencyName, :enabled,
                        :version, now())
                ON CONFLICT (user_id) DO UPDATE SET
                    full_name = EXCLUDED.full_name, email = EXCLUDED.email, phone = EXCLUDED.phone,
                    phone_verified = EXCLUDED.phone_verified, role = EXCLUDED.role,
                    agency_name = EXCLUDED.agency_name, enabled = EXCLUDED.enabled,
                    version = EXCLUDED.version, updated_at = now()
                -- <= rather than <: a producer without versions sends 0 every time,
                -- and then the latest delivery should win.
                WHERE user_contacts.version <= EXCLUDED.version
                """)
                .param("userId", user.userId())
                .param("fullName", truncate(user.fullName(), 120))
                .param("email", truncate(user.email(), 254))
                .param("phone", truncate(user.phone(), 20))
                .param("phoneVerified", user.phoneVerified())
                .param("role", user.role() == null ? null : user.role().name())
                .param("agencyName", truncate(user.agencyName(), 120))
                .param("enabled", user.enabled())
                .param("version", version)
                .update() == 1;
    }

    public Optional<UserContact> find(UUID userId) {
        return jdbc.sql("""
                SELECT user_id, full_name, email, phone, phone_verified, role, agency_name, enabled
                  FROM user_contacts WHERE user_id = :id
                """)
                .param("id", userId)
                .query((rs, rowNum) -> new UserContact(rs.getObject("user_id", UUID.class), rs.getString("full_name"),
                        rs.getString("email"), rs.getString("phone"), rs.getBoolean("phone_verified"),
                        role(rs.getString("role")), rs.getString("agency_name"), rs.getBoolean("enabled")))
                .optional();
    }

    private static Role role(String value) {
        if (value == null) {
            return null;
        }
        try {
            return Role.valueOf(value);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
