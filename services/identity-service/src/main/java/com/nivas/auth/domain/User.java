package com.nivas.auth.domain;

import com.nivas.contracts.identity.Role;

import java.util.Objects;
import java.time.Instant;
import java.util.UUID;

import com.nivas.common.AuditableEntity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "users")
public class User extends AuditableEntity {

    @Id
    @GeneratedValue
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    /**
     * Stored in a {@code citext} column, so uniqueness is case-insensitive at the
     * database level rather than depending on every call site remembering to
     * lower-case.
     *
     * <p>{@code columnDefinition} is required, not decorative: citext reports as
     * JDBC type {@code OTHER}, while Hibernate expects {@code VARCHAR} for a
     * String. Without this, {@code ddl-auto: validate} refuses to start the
     * application at all. Binding still works normally — Postgres casts
     * varchar to citext implicitly.
     */
    @Column(name = "email", columnDefinition = "citext")
    private String email;

    /** Null for accounts created by phone OTP, which have no password to check. */
    @Column(name = "password_hash")
    private String passwordHash;

    @Column(name = "full_name", nullable = false, length = 120)
    private String fullName;

    @Column(name = "phone", length = 20)
    private String phone;

    @Enumerated(EnumType.STRING)
    @Column(name = "role", nullable = false, length = 16)
    private Role role = Role.SEEKER;

    @Column(name = "enabled", nullable = false)
    private boolean enabled = true;

    @Column(name = "email_verified", nullable = false)
    private boolean emailVerified = false;

    /**
     * Set only by a successful OTP check. A phone typed into a form proves
     * nothing; one that received and returned a code is an identity, and is what
     * phone sign-in looks accounts up by.
     */
    @Column(name = "phone_verified", nullable = false)
    private boolean phoneVerified = false;

    /** Set once, when the owner deletes the account; the row is anonymised at the same moment. */
    @Column(name = "deleted_at")
    private Instant deletedAt;

    /** Agent profile (F-30, BE3-16): self-declared; shown on an agent's listings. */
    @Column(name = "agency_name", length = 120)
    private String agencyName;

    @Column(name = "agent_rera_number", length = 50)
    private String agentReraNumber;

    @Column(name = "agent_rera_state", length = 40)
    private String agentReraState;

    /** Shown wherever a deleted account's name is still referenced. */
    public static final String DELETED_NAME = "Deleted user";

    protected User() {
        // for JPA
    }

    public User(String email, String passwordHash, String fullName, String phone, Role role) {
        // Normalised here so it is impossible to persist a non-normalised address,
        // whatever the call site does.
        this.email = normaliseEmail(email);
        this.passwordHash = passwordHash;
        this.fullName = fullName;
        this.phone = phone;
        this.role = role;
    }

    /**
     * Lower-cases and trims an address.
     *
     * <p>Locale.ROOT is deliberate: the Turkish locale lower-cases 'I' to a
     * dotless 'ı', which would make a user's own address stop matching depending
     * on the server's default locale.
     */
    public static String normaliseEmail(String email) {
        return email == null ? null : email.trim().toLowerCase(java.util.Locale.ROOT);
    }

    public UUID getId() {
        return id;
    }

    public String getEmail() {
        return email;
    }

    public String getPasswordHash() {
        return passwordHash;
    }

    public void setPasswordHash(String passwordHash) {
        this.passwordHash = passwordHash;
    }

    public String getFullName() {
        return fullName;
    }

    public void setFullName(String fullName) {
        this.fullName = fullName;
    }

    public String getPhone() {
        return phone;
    }

    public void setPhone(String phone) {
        this.phone = phone;
    }

    public Role getRole() {
        return role;
    }

    public void setRole(Role role) {
        this.role = role;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isPhoneVerified() {
        return phoneVerified;
    }

    public void markPhoneVerified(String phone) {
        this.phone = phone;
        this.phoneVerified = true;
    }

    /** An account created by proving control of a phone number, with no email or password yet. */
    public static User fromVerifiedPhone(String phone, String fullName, Role role) {
        User user = new User(null, null, fullName, phone, role);
        user.phoneVerified = true;
        return user;
    }

    /**
     * Deletes the account the way F-31 means it: everything that identifies the
     * person is cleared, the account is disabled for good, and the id stays so
     * leads, listings and the audit that refer to it still resolve.
     */
    public void anonymise(Instant now) {
        this.email = null;
        this.passwordHash = null;
        this.fullName = DELETED_NAME;
        this.phone = null;
        this.phoneVerified = false;
        this.emailVerified = false;
        this.enabled = false;
        this.deletedAt = now;
        this.agencyName = null;
        this.agentReraNumber = null;
        this.agentReraState = null;
    }

    public boolean isDeleted() {
        return deletedAt != null;
    }

    public Instant getDeletedAt() {
        return deletedAt;
    }

    public boolean hasPassword() {
        return passwordHash != null;
    }

    /**
     * Replaces the email with one whose verification link was just confirmed
     * (BE3-16). The address and its verified flag change together, never apart
     * (review B3-W0-3).
     */
    public void confirmEmail(String email) {
        this.email = normaliseEmail(email);
        this.emailVerified = true;
    }

    public String getAgencyName() {
        return agencyName;
    }

    public String getAgentReraNumber() {
        return agentReraNumber;
    }

    public String getAgentReraState() {
        return agentReraState;
    }

    public void setAgentProfile(String agencyName, String agentReraNumber, String agentReraState) {
        this.agencyName = agencyName;
        this.agentReraNumber = agentReraNumber;
        this.agentReraState = agentReraState;
    }

    public boolean isEmailVerified() {
        return emailVerified;
    }

    public void setEmailVerified(boolean emailVerified) {
        this.emailVerified = emailVerified;
    }

    /**
     * Identity is the surrogate key only, and only once assigned. Entities that
     * have not been persisted are equal by reference — the usual JPA contract that
     * keeps a transient entity from colliding with others inside a HashSet.
     */
    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof User user) || id == null) {
            return false;
        }
        return id.equals(user.id);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(id);
    }
}
