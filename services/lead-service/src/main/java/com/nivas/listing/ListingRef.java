package com.nivas.listing;

import java.time.Instant;
import java.util.UUID;

import com.nivas.contracts.listing.PropertyStatus;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * What lead-service knows about a listing, replicated from {@code nivas.listing.v1}.
 *
 * <p>Read-only from this service's point of view: rows are written only by
 * {@link ListingRefRepository#upsert}, which refuses to go backwards in version.
 * There is deliberately no setter, so nothing can "fix up" a replica row locally
 * and drift from the listing it mirrors.
 */
@Entity
@Table(name = "listing_ref")
public class ListingRef {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "owner_id", nullable = false)
    private UUID ownerId;

    @Column(name = "title", nullable = false, length = 180)
    private String title;

    @Column(name = "city", length = 80)
    private String city;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private PropertyStatus status;

    @Column(name = "version", nullable = false)
    private long version;

    /** {@code OWNER} or {@code AGENT} as published; null until an event carries it. */
    @Column(name = "seller_type", length = 16)
    private String sellerType;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    // Public display fields for "My enquiries" (BE3-14).
    @Column(name = "ref", length = 16)
    private String ref;

    @Column(name = "slug", length = 200)
    private String slug;

    @Column(name = "locality_name", length = 120)
    private String localityName;

    @Column(name = "price", precision = 14, scale = 2)
    private java.math.BigDecimal price;

    @Column(name = "cover_image_url", length = 500)
    private String coverImageUrl;

    public String getRef() {
        return ref;
    }

    public String getSlug() {
        return slug;
    }

    public String getLocalityName() {
        return localityName;
    }

    public java.math.BigDecimal getPrice() {
        return price;
    }

    public String getCoverImageUrl() {
        return coverImageUrl;
    }

    /** Shown in search and enquirable right now. */
    public boolean isLive() {
        return isEnquirable();
    }

    protected ListingRef() {
        // for JPA
    }

    public UUID getId() {
        return id;
    }

    public UUID getOwnerId() {
        return ownerId;
    }

    public String getTitle() {
        return title;
    }

    public String getCity() {
        return city;
    }

    public PropertyStatus getStatus() {
        return status;
    }

    public long getVersion() {
        return version;
    }

    public String getSellerType() {
        return sellerType;
    }

    public boolean isOwnedBy(UUID userId) {
        return ownerId.equals(userId);
    }

    public boolean isEnquirable() {
        return status != null && status.isSearchable();
    }
}
