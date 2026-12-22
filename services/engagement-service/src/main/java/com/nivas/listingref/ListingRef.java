package com.nivas.listingref;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.listing.Amenity;
import com.nivas.contracts.listing.PropertyStatus;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * This service's copy of a listing, as of the newest snapshot it has seen.
 *
 * <p>Narrow on purpose (ADR 0008, rule 1): the fields a shortlist card, a
 * comparison table and the instant-alert matcher read, and nothing else. No
 * description, no address line, no owner — if a feature here needs those, it
 * belongs on the listing page, which listing-service serves.
 *
 * <p>Enum-valued attributes are kept as their names. The replica must accept
 * whatever listing-service sends; a value this build does not know yet should
 * render as text rather than fail the consumer and dead-letter the snapshot.
 */
@Entity
@Table(name = "listing_ref")
public class ListingRef {

    @Id
    private UUID id;

    /** Not {@code @Version}: this is the producer's row version, compared by hand. */
    @Column(nullable = false)
    private long version;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private PropertyStatus status;

    private String title;

    /** The public reference ({@code /properties/{ref}}); null until listing-service sends it. */
    private String ref;
    /** The URL slug ({@code /properties/{slug}-{ref}}, BE3-18); null until a snapshot carries it. */
    private String slug;
    private String listingType;
    private String propertyType;
    private String possessionStatus;
    private String tenantPreference;
    private String facing;
    private String furnishing;
    private String amenities;

    private Short bedrooms;
    private Short bathrooms;
    private Short balconies;
    private Short floorNumber;
    private Short totalFloors;
    private Short ageYears;
    private Integer areaSqft;

    private BigDecimal price;
    private BigDecimal pricePerSqft;
    private BigDecimal priceDropPercent;
    private BigDecimal maintenanceMonthly;
    private boolean priceNegotiable;

    private UUID localityId;
    private String localitySlug;
    private String localityName;
    private String city;
    private Double latitude;
    private Double longitude;

    private String reraId;
    private boolean verified;
    private int imageCount;
    private String coverImageUrl;
    private long viewCount;

    private LocalDate availableFrom;
    private Instant publishedAt;
    private Instant firstSeenActiveAt;
    private Instant replicatedAt;

    protected ListingRef() {
        // JPA
    }

    public ListingRef(UUID id) {
        this.id = id;
        this.version = -1;
    }

    /**
     * Applies a snapshot if it is newer than what is held.
     *
     * <p>Strictly newer: an equal version is a redelivery or a re-publish of the
     * same row, and an older one is a reordering. Either way the replica already
     * reflects at least that state, which is the whole convergence argument.
     *
     * @return false when the snapshot was stale and nothing changed
     */
    public boolean apply(ListingSnapshot s, Instant now) {
        if (s.version() <= version) {
            return false;
        }
        this.version = s.version();
        this.status = s.status();
        this.title = s.title();
        this.ref = s.ref();
        this.slug = s.slug();
        this.listingType = name(s.listingType());
        this.propertyType = name(s.propertyType());
        this.possessionStatus = name(s.possessionStatus());
        this.tenantPreference = name(s.tenantPreference());
        this.facing = name(s.facing());
        this.furnishing = name(s.furnishing());
        this.amenities = s.amenities() == null || s.amenities().isEmpty() ? null
                : s.amenities().stream().filter(Objects::nonNull).map(Enum::name).collect(Collectors.joining(","));
        this.bedrooms = s.bedrooms();
        this.bathrooms = s.bathrooms();
        this.balconies = s.balconies();
        this.floorNumber = s.floorNumber();
        this.totalFloors = s.totalFloors();
        this.ageYears = s.ageYears();
        // Carpet area is what buyers compare; built-up is the fallback — the
        // same choice the search card makes, so the two never disagree.
        this.areaSqft = s.carpetAreaSqft() != null ? s.carpetAreaSqft() : s.builtUpAreaSqft();
        this.price = s.price();
        this.pricePerSqft = s.pricePerSqft();
        this.priceDropPercent = s.priceDropPercent();
        this.maintenanceMonthly = s.maintenanceMonthly();
        this.priceNegotiable = s.priceNegotiable();
        this.localityId = s.localityId();
        this.localitySlug = s.localitySlug();
        this.localityName = s.localityName();
        this.city = s.city();
        this.latitude = s.latitude();
        this.longitude = s.longitude();
        this.reraId = s.reraId();
        this.verified = s.verified();
        this.imageCount = s.imageCount();
        this.coverImageUrl = s.coverImageUrl();
        this.viewCount = s.viewCount();
        this.availableFrom = s.availableFrom();
        this.publishedAt = s.publishedAt();
        this.replicatedAt = now;
        return true;
    }

    public String getRef() {
        return ref;
    }

    public String getSlug() {
        return slug;
    }

    public boolean isActive() {
        return status == PropertyStatus.ACTIVE;
    }

    /**
     * A draft or a listing awaiting review is not public anywhere: listing-service
     * answers 404 for it, so nothing here may show its title, price or
     * coordinates either (API-5).
     */
    public boolean isUnpublished() {
        return isUnpublished(status);
    }

    public static boolean isUnpublished(PropertyStatus status) {
        return status == PropertyStatus.DRAFT || status == PropertyStatus.PENDING_REVIEW;
    }

    public boolean hasBeenSeenActive() {
        return firstSeenActiveAt != null;
    }

    /** An event announced this listing as live. Sticky: only the first one counts. */
    public void markSeenActive(Instant at) {
        if (firstSeenActiveAt == null) {
            this.firstSeenActiveAt = at;
        }
    }

    public List<String> amenityNames() {
        return amenities == null ? List.of() : Arrays.asList(amenities.split(","));
    }

    /** Whether this listing carries the given amenity, tolerant of names this build does not know. */
    public boolean hasAmenity(Amenity amenity) {
        return amenityNames().contains(amenity.name());
    }

    private static String name(Enum<?> value) {
        return value == null ? null : value.name();
    }

    public UUID getId() {
        return id;
    }

    public long getVersion() {
        return version;
    }

    public PropertyStatus getStatus() {
        return status;
    }

    public String getTitle() {
        return title;
    }

    public String getListingType() {
        return listingType;
    }

    public String getPropertyType() {
        return propertyType;
    }

    public String getPossessionStatus() {
        return possessionStatus;
    }

    public String getTenantPreference() {
        return tenantPreference;
    }

    public String getFacing() {
        return facing;
    }

    public String getFurnishing() {
        return furnishing;
    }

    public Short getBedrooms() {
        return bedrooms;
    }

    public Short getBathrooms() {
        return bathrooms;
    }

    public Short getBalconies() {
        return balconies;
    }

    public Short getFloorNumber() {
        return floorNumber;
    }

    public Short getTotalFloors() {
        return totalFloors;
    }

    public Short getAgeYears() {
        return ageYears;
    }

    public Integer getAreaSqft() {
        return areaSqft;
    }

    public BigDecimal getPrice() {
        return price;
    }

    public BigDecimal getPricePerSqft() {
        return pricePerSqft;
    }

    public BigDecimal getPriceDropPercent() {
        return priceDropPercent;
    }

    public BigDecimal getMaintenanceMonthly() {
        return maintenanceMonthly;
    }

    public boolean isPriceNegotiable() {
        return priceNegotiable;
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

    public String getCity() {
        return city;
    }

    public Double getLatitude() {
        return latitude;
    }

    public Double getLongitude() {
        return longitude;
    }

    public String getReraId() {
        return reraId;
    }

    public boolean isVerified() {
        return verified;
    }

    public int getImageCount() {
        return imageCount;
    }

    public String getCoverImageUrl() {
        return coverImageUrl;
    }

    public long getViewCount() {
        return viewCount;
    }

    public LocalDate getAvailableFrom() {
        return availableFrom;
    }

    public Instant getPublishedAt() {
        return publishedAt;
    }

    public Instant getFirstSeenActiveAt() {
        return firstSeenActiveAt;
    }

    public Instant getReplicatedAt() {
        return replicatedAt;
    }
}
