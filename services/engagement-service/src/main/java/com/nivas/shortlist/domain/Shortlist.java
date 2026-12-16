package com.nivas.shortlist.domain;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** One saved listing. */
@Entity
@Table(name = "shortlists")
public class Shortlist {

    @Id
    @Column(nullable = false, updatable = false)
    private UUID id;

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "property_id", nullable = false, updatable = false)
    private UUID propertyId;

    /**
     * Why it was saved.
     *
     * <p>The thing a buyer forgets first when comparing a dozen homes a
     * fortnight later, and the reason a bare list of thumbnails stops being
     * useful past about six entries.
     */
    @Column(name = "note", length = 280)
    private String note;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected Shortlist() {
        // JPA
    }

    public Shortlist(UUID userId, UUID propertyId, String note) {
        this.id = UUID.randomUUID();
        this.userId = userId;
        this.propertyId = propertyId;
        this.note = note;
        this.createdAt = Instant.now();
    }

    public void editNote(String note) {
        this.note = note;
    }

    public UUID getId() {
        return id;
    }

    public UUID getUserId() {
        return userId;
    }

    public UUID getPropertyId() {
        return propertyId;
    }

    public String getNote() {
        return note;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
