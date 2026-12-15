package com.nivas.review.domain;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * One resident's view of a neighbourhood.
 *
 * <p>Attached to a locality rather than a listing, deliberately. Nobody can
 * honestly review a flat they have never lived in, and listing-level reviews
 * reward whoever is paying for placement — the incentive runs the wrong way.
 * What a buyer wants to know (is it safe after dark, can I get to work, is there
 * water in April) is a property of the neighbourhood, and the people who can
 * answer it are the ones who live there.
 */
@Entity
@Table(name = "locality_reviews")
public class LocalityReview {

    @Id
    @Column(nullable = false, updatable = false)
    private UUID id;

    @Column(name = "locality_id", nullable = false, updatable = false)
    private UUID localityId;

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(nullable = false)
    private short rating;

    /*
     * Nullable on purpose. Someone who drives has no useful opinion on the
     * metro, and making the field mandatory would fill the average with guesses
     * — which is worse than a smaller, honest sample.
     */
    @Column(name = "safety")
    private Short safety;

    @Column(name = "connectivity")
    private Short connectivity;

    @Column(name = "amenities")
    private Short amenities;

    @Column(name = "greenery")
    private Short greenery;

    @Column(name = "value_for_money")
    private Short valueForMoney;

    @Column(length = 120)
    private String title;

    @Column(length = 4000)
    private String body;

    /** Context for the reader: a three-year resident and a weekend visitor differ. */
    @Column(name = "years_lived")
    private Short yearsLived;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected LocalityReview() {
        // JPA
    }

    public LocalityReview(UUID localityId, UUID userId, short rating) {
        this.id = UUID.randomUUID();
        this.localityId = localityId;
        this.userId = userId;
        this.rating = rating;
        this.createdAt = Instant.now();
        this.updatedAt = this.createdAt;
    }

    public void update(short rating, Short safety, Short connectivity, Short amenities,
            Short greenery, Short valueForMoney, String title, String body, Short yearsLived) {
        this.rating = rating;
        this.safety = safety;
        this.connectivity = connectivity;
        this.amenities = amenities;
        this.greenery = greenery;
        this.valueForMoney = valueForMoney;
        this.title = title;
        this.body = body;
        this.yearsLived = yearsLived;
        this.updatedAt = Instant.now();
    }

    public UUID getId() {
        return id;
    }

    public UUID getLocalityId() {
        return localityId;
    }

    public UUID getUserId() {
        return userId;
    }

    public short getRating() {
        return rating;
    }

    public Short getSafety() {
        return safety;
    }

    public Short getConnectivity() {
        return connectivity;
    }

    public Short getAmenities() {
        return amenities;
    }

    public Short getGreenery() {
        return greenery;
    }

    public Short getValueForMoney() {
        return valueForMoney;
    }

    public String getTitle() {
        return title;
    }

    public String getBody() {
        return body;
    }

    public Short getYearsLived() {
        return yearsLived;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
