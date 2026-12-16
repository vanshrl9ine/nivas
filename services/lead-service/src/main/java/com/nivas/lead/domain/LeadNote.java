package com.nivas.lead.domain;

import java.time.Instant;
import java.util.UUID;

import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityListeners;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * A private note the owner keeps on an enquiry ("called, wants a Sunday visit").
 *
 * <p>Append-only on purpose: a CRM history that can be silently rewritten is not
 * a history. Notes never leave this service — they are not in {@code LeadEvent}.
 */
@Entity
@Table(name = "lead_notes")
@EntityListeners(AuditingEntityListener.class)
public class LeadNote {

    @Id
    @GeneratedValue
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "lead_id", nullable = false, updatable = false)
    private UUID leadId;

    /** The seller who wrote it; null for an anonymous enquirer's repeat message. */
    @Column(name = "author_id", updatable = false)
    private UUID authorId;

    /** A repeat enquiry's message (BE3-05), not the seller's own note. */
    @Column(name = "from_enquirer", nullable = false, updatable = false)
    private boolean fromEnquirer;

    @Column(name = "body", nullable = false, length = 2000, updatable = false)
    private String body;

    @CreatedDate
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected LeadNote() {
        // for JPA
    }

    public LeadNote(UUID leadId, UUID authorId, String body) {
        this.leadId = leadId;
        this.authorId = authorId;
        this.body = body;
    }

    /** A repeat enquiry's message, kept on the lead it repeats (BE3-05). */
    public static LeadNote fromEnquirer(UUID leadId, UUID seekerId, String body) {
        LeadNote note = new LeadNote(leadId, seekerId, body);
        note.fromEnquirer = true;
        return note;
    }

    public boolean isFromEnquirer() {
        return fromEnquirer;
    }

    public UUID getId() {
        return id;
    }

    public UUID getLeadId() {
        return leadId;
    }

    public UUID getAuthorId() {
        return authorId;
    }

    public String getBody() {
        return body;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
