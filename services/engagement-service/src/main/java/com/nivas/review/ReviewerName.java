package com.nivas.review;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * The one fact about a user that a review shows: their first name.
 *
 * <p>Replicated from {@code nivas.user.v1} and reduced on arrival. Storing the
 * full name (or the email) here would mean this service holds personal data it
 * never displays, which is a liability with no feature attached.
 */
@Entity
@Table(name = "reviewer_names")
public class ReviewerName {

    @Id
    private UUID userId;

    @Column(name = "first_name", length = 80)
    private String firstName;

    /** The producer's aggregate version; not a JPA {@code @Version}. */
    @Column(nullable = false)
    private long version;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected ReviewerName() {
        // JPA
    }

    public ReviewerName(UUID userId) {
        this.userId = userId;
        this.version = -1;
    }

    /** @return false when the event is older than what is held */
    public boolean apply(String fullName, long eventVersion, Instant now) {
        if (eventVersion != 0 && eventVersion <= version) {
            return false;
        }
        this.firstName = firstNameOf(fullName);
        this.version = Math.max(eventVersion, version);
        this.updatedAt = now;
        return true;
    }

    static String firstNameOf(String fullName) {
        if (fullName == null || fullName.isBlank()) {
            return null;
        }
        String first = fullName.trim().split("\\s+")[0];
        return first.length() > 80 ? first.substring(0, 80) : first;
    }

    public UUID getUserId() {
        return userId;
    }

    public String getFirstName() {
        return firstName;
    }
}
