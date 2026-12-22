package com.nivas.seller;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * The contact details a listing page shows, replicated from {@code nivas.user.v1}.
 *
 * <p>Only what a buyer sees: name and phone. No email, no credentials. If the
 * event has not arrived yet the detail page shows the listing without a name
 * rather than failing.
 */
@Entity
@Table(name = "seller_profiles")
public class SellerProfile {

    @Id
    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "full_name", nullable = false, length = 120)
    private String fullName;

    @Column(name = "phone", length = 20)
    private String phone;

    @Column(name = "role", nullable = false, length = 16)
    private String role;

    /**
     * OWNER or AGENT as buyers see it. Follows the role, except that ADMIN
     * leaves it as it was: an admin who also sells keeps their seller type, and
     * no public payload ever says ADMIN.
     */
    @Column(name = "seller_type", length = 8)
    private String sellerType;

    @Column(name = "phone_verified", nullable = false)
    private boolean phoneVerified;

    @Column(name = "agency_name", length = 160)
    private String agencyName;

    @Column(name = "agent_rera_number", length = 64)
    private String agentReraNumber;

    @Column(name = "agent_rera_state", length = 80)
    private String agentReraState;

    /** False once the account is deactivated or deleted: nothing of theirs may go live. */
    @Column(name = "enabled", nullable = false)
    private boolean enabled = true;

    @Column(name = "source_version", nullable = false)
    private long sourceVersion;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected SellerProfile() {
    }

    public SellerProfile(UUID userId) {
        this.userId = userId;
        this.sourceVersion = -1;
    }

    /** The full {@code apply} for an enabled account without the public details. */
    public boolean apply(String fullName, String phone, String role, long version) {
        return apply(fullName, phone, role, version, false, null, null, null, true);
    }

    /** @return false when the event is older than the copy already held */
    public boolean apply(String fullName, String phone, String role, long version, boolean phoneVerified,
            String agencyName, String agentReraNumber, String agentReraState, boolean enabled) {
        if (version < sourceVersion) {
            return false;
        }
        this.fullName = fullName;
        this.phone = phone;
        this.role = role;
        if ("AGENT".equals(role)) {
            this.sellerType = "AGENT";
        } else if (!"ADMIN".equals(role) || this.sellerType == null) {
            this.sellerType = "OWNER";
        }
        this.phoneVerified = phoneVerified;
        this.agencyName = agencyName;
        this.agentReraNumber = agentReraNumber;
        this.agentReraState = agentReraState;
        this.enabled = enabled;
        this.sourceVersion = version;
        this.updatedAt = Instant.now();
        return true;
    }

    public UUID getUserId() {
        return userId;
    }

    public String getFullName() {
        return fullName;
    }

    public String getPhone() {
        return phone;
    }

    public String getRole() {
        return role;
    }

    public boolean isPhoneVerified() {
        return phoneVerified;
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

    public boolean isEnabled() {
        return enabled;
    }

    /** OWNER or AGENT; never ADMIN. */
    public com.nivas.contracts.listing.SellerType getSellerType() {
        return "AGENT".equals(sellerType) ? com.nivas.contracts.listing.SellerType.AGENT
                : com.nivas.contracts.listing.SellerType.OWNER;
    }

    /** The identity event version this replica row was last built from. */
    public long getSourceVersion() {
        return sourceVersion;
    }
}
