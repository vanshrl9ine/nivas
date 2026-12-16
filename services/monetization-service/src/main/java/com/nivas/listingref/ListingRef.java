package com.nivas.listingref;

import java.time.Instant;
import java.util.UUID;

import com.nivas.common.Slugs;
import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.listing.PropertyStatus;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * monetization-service's narrow copy of a listing, fed by {@code nivas.listing.v1}.
 *
 * <p>Only what billing decides with: who owns it (only the owner may promote
 * it), where it is (the default scope of a booking) and whether it is live (a
 * placement on a listing that is not ACTIVE is never served). Deliberately not
 * the listing: anything a page renders comes from search or listing-service.
 *
 * <p>{@code sourceVersion} is the snapshot's committed row version, so a late,
 * older event can never overwrite a newer one.
 */
@Entity
@Table(name = "listing_ref")
public class ListingRef {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "owner_id", nullable = false)
    private UUID ownerId;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private PropertyStatus status;

    @Column(name = "title", length = 180)
    private String title;

    @Column(name = "city", length = 80)
    private String city;

    @Column(name = "state", length = 80)
    private String state;

    /** The scope key of the listing's CITY surfaces (BE2-14). */
    @Column(name = "city_slug", length = 80)
    private String citySlug;

    @Column(name = "locality_id")
    private UUID localityId;

    @Column(name = "locality_slug", length = 160)
    private String localitySlug;

    @Column(name = "locality_name", length = 120)
    private String localityName;

    /** RENT or SALE; null until the listing's next snapshot after V10. */
    @Column(name = "listing_type", length = 10)
    private String listingType;

    @Column(name = "property_type", length = 24)
    private String propertyType;

    @Column(name = "bedrooms")
    private Short bedrooms;

    /** The listing's public ref (BE2-22 notice links); null until its next snapshot after V12. */
    @Column(name = "ref", length = 32)
    private String ref;

    @Column(name = "source_version", nullable = false)
    private long sourceVersion;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected ListingRef() {
    }

    public ListingRef(UUID id) {
        this.id = id;
        this.sourceVersion = -1;
    }

    /** @return false when the snapshot is older than the copy already held */
    public boolean apply(ListingSnapshot snapshot) {
        if (snapshot.version() < sourceVersion) {
            return false;
        }
        this.ownerId = snapshot.ownerId();
        this.status = snapshot.status();
        this.title = truncate(snapshot.title(), 180);
        this.city = snapshot.city();
        // Sent by listing-service from BE1-02; derived the same way until then.
        this.citySlug = snapshot.citySlug() != null && !snapshot.citySlug().isBlank()
                ? snapshot.citySlug()
                : emptyToNull(Slugs.slugify(snapshot.city()));
        this.state = snapshot.state();
        this.localityId = snapshot.localityId();
        this.localitySlug = snapshot.localitySlug();
        this.localityName = snapshot.localityName();
        this.listingType = snapshot.listingType() == null ? null : snapshot.listingType().name();
        this.propertyType = snapshot.propertyType() == null ? null : snapshot.propertyType().name();
        this.bedrooms = snapshot.bedrooms();
        this.ref = truncate(snapshot.ref(), 32);
        this.sourceVersion = snapshot.version();
        this.updatedAt = Instant.now();
        return true;
    }

    public boolean isActive() {
        return status == PropertyStatus.ACTIVE;
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    private static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }

    public UUID getId() {
        return id;
    }

    public UUID getOwnerId() {
        return ownerId;
    }

    public PropertyStatus getStatus() {
        return status;
    }

    public String getTitle() {
        return title;
    }

    public String getCity() {
        return city;
    }

    /** The city slug; derived from the city name for a row written before it was kept. */
    public String getCitySlug() {
        return citySlug != null ? citySlug : emptyToNull(Slugs.slugify(city));
    }

    public String getState() {
        return state;
    }

    public UUID getLocalityId() {
        return localityId;
    }

    public String getLocalitySlug() {
        return localitySlug;
    }

    public String getLocalityName() {
        return localityName;
    }

    public String getListingType() {
        return listingType;
    }

    public String getPropertyType() {
        return propertyType;
    }

    public Short getBedrooms() {
        return bedrooms;
    }

    public String getRef() {
        return ref;
    }

    public long getSourceVersion() {
        return sourceVersion;
    }
}
