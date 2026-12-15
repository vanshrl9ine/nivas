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

    /** @return false when the event is older than the copy already held */
    public boolean apply(String fullName, String phone, String role, long version) {
        if (version < sourceVersion) {
            return false;
        }
        this.fullName = fullName;
        this.phone = phone;
        this.role = role;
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
}
