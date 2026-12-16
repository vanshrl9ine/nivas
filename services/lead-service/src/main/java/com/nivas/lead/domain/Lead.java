package com.nivas.lead.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

import com.nivas.common.exception.BadRequestException;
import com.nivas.common.AuditableEntity;
import com.nivas.listing.ListingRef;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

/**
 * An enquiry against a listing.
 *
 * <p>Leads are the product's revenue event, which is why the table carries an
 * idempotency key: a double-tapped "Contact owner" button must not bill the
 * owner twice or show them a duplicate.
 *
 * <p>The listing is the local replica, not the listing itself: its owner is
 * what decides who may read this lead, and the replica keeps that answer local.
 */
@Entity
@Table(name = "leads")
public class Lead extends AuditableEntity {

    /**
     * The {@code source} of a lead created by a contact reveal (BE3-03). Set only
     * by lead-service itself: an enquiry that claims it is stored as {@code WEB}.
     */
    public static final String SOURCE_CONTACT_REVEAL = "CONTACT_REVEAL";

    @Id
    @GeneratedValue
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "listing_id", nullable = false, updatable = false)
    private ListingRef listing;

    /** Null for enquiries from signed-out visitors. A user id from identity-service. */
    @Column(name = "seeker_id", updatable = false)
    private UUID seekerId;

    @Column(name = "name", nullable = false, length = 120)
    private String name;

    /** citext, so Hibernate needs the explicit definition. Null only on a reveal by a phone-only account. */
    @Column(name = "email", columnDefinition = "citext")
    private String email;

    @Column(name = "phone", nullable = false, length = 20)
    private String phone;

    @Column(name = "message", length = 1000)
    private String message;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private LeadStatus status = LeadStatus.NEW;

    @Column(name = "source", nullable = false, length = 32)
    private String source = "WEB";

    @Column(name = "idempotency_key", length = 80, updatable = false)
    private String idempotencyKey;

    @Column(name = "dedupe_key", nullable = false, length = 64, updatable = false)
    private String dedupeKey;

    /** The basis of the response-time metric; set once, never moved. */
    @Column(name = "first_responded_at")
    private Instant firstRespondedAt;

    @Column(name = "follow_up_at")
    private Instant followUpAt;

    /** Set when the reminder for the current {@link #followUpAt} has been sent. */
    @Column(name = "follow_up_notified_at")
    private Instant followUpNotifiedAt;

    protected Lead() {
        // for JPA
    }

    public Lead(ListingRef listing, UUID seekerId, String name, String email, String phone, String message,
            String source, String idempotencyKey, String dedupeKey) {
        this.listing = listing;
        this.seekerId = seekerId;
        this.name = name;
        this.email = email;
        this.phone = phone;
        this.message = message;
        this.source = source == null ? "WEB" : source;
        this.idempotencyKey = idempotencyKey;
        this.dedupeKey = dedupeKey;
    }

    /**
     * Does not touch {@link #firstRespondedAt}: only the owner acting on the lead
     * is a response, and who is acting is the service's knowledge, not the entity's.
     *
     * @return whether anything changed, i.e. whether an event is due
     */
    public boolean moveTo(LeadStatus target) {
        if (status == target) {
            return false;
        }
        if (!status.canTransitionTo(target)) {
            throw new BadRequestException("Cannot move an enquiry from " + status + " to " + target);
        }
        this.status = target;
        // A reminder to chase a lead that is closed or spam is only noise.
        if (target == LeadStatus.CLOSED || target == LeadStatus.SPAM) {
            this.followUpAt = null;
            this.followUpNotifiedAt = null;
        }
        return true;
    }

    /** @return true the first time only */
    public boolean markResponded(Instant now) {
        if (firstRespondedAt != null) {
            return false;
        }
        this.firstRespondedAt = now;
        return true;
    }

    /** Moving the reminder re-arms it; null clears it. */
    public void scheduleFollowUp(Instant at) {
        this.followUpAt = at;
        this.followUpNotifiedAt = null;
    }

    public void followUpNotified(Instant now) {
        this.followUpNotifiedAt = now;
    }

    public UUID getId() {
        return id;
    }

    public ListingRef getListing() {
        return listing;
    }

    public UUID getSeekerId() {
        return seekerId;
    }

    public String getName() {
        return name;
    }

    public String getEmail() {
        return email;
    }

    public String getPhone() {
        return phone;
    }

    public String getMessage() {
        return message;
    }

    public LeadStatus getStatus() {
        return status;
    }

    public String getSource() {
        return source;
    }

    public boolean isContactReveal() {
        return SOURCE_CONTACT_REVEAL.equals(source);
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public String getDedupeKey() {
        return dedupeKey;
    }

    public Instant getFirstRespondedAt() {
        return firstRespondedAt;
    }

    public Instant getFollowUpAt() {
        return followUpAt;
    }

    public Instant getFollowUpNotifiedAt() {
        return followUpNotifiedAt;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof Lead lead) || id == null) {
            return false;
        }
        return id.equals(lead.id);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(id);
    }
}
