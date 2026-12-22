package com.nivas.catalog.domain;

import com.nivas.contracts.listing.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.hibernate.annotations.BatchSize;

import com.nivas.common.AuditableEntity;
import com.nivas.common.exception.ApiException;
import com.nivas.common.exception.BadRequestException;
import com.nivas.common.exception.ValidationException;

import jakarta.persistence.CascadeType;
import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OrderBy;
import jakarta.persistence.Table;

/**
 * The listing aggregate root — the single place where a listing's invariants live.
 *
 * <p>State changes go through the named methods on this class ({@link #publish},
 * {@link #markSold}, …) rather than open setters. Anything that changes what a
 * searcher would see also bumps {@link #searchRelevantVersion}, which is what the
 * service layer uses to decide whether an outbox event is warranted. Editing a
 * typo in the description should not cost a reindex.
 */
@Entity
@Table(name = "properties")
public class Property extends AuditableEntity {

    @Id
    @GeneratedValue
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    /**
     * The seller, by id only. Accounts live in identity-service; there is no
     * foreign key to enforce and no entity to join, which is the point.
     */
    @Column(name = "owner_id", nullable = false, updatable = false)
    private UUID ownerId;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "locality_id")
    private Locality locality;

    @Column(name = "title", nullable = false, length = 180)
    private String title;

    @Column(name = "description")
    private String description;

    @Enumerated(EnumType.STRING)
    @Column(name = "listing_type", nullable = false, length = 16)
    private ListingType listingType;

    @Enumerated(EnumType.STRING)
    @Column(name = "property_type", nullable = false, length = 24)
    private PropertyType propertyType;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private PropertyStatus status = PropertyStatus.DRAFT;

    @Column(name = "bedrooms")
    private Short bedrooms;

    @Column(name = "bathrooms")
    private Short bathrooms;

    @Column(name = "balconies")
    private Short balconies;

    @Enumerated(EnumType.STRING)
    @Column(name = "furnishing", length = 16)
    private Furnishing furnishing;

    @Column(name = "carpet_area_sqft")
    private Integer carpetAreaSqft;

    @Column(name = "built_up_area_sqft")
    private Integer builtUpAreaSqft;

    @Column(name = "floor_number")
    private Short floorNumber;

    @Column(name = "total_floors")
    private Short totalFloors;

    @Column(name = "age_years")
    private Short ageYears;

    @Column(name = "price", nullable = false, precision = 14, scale = 2)
    private BigDecimal price;

    @Column(name = "maintenance_monthly", precision = 12, scale = 2)
    private BigDecimal maintenanceMonthly;

    @Column(name = "security_deposit", precision = 14, scale = 2)
    private BigDecimal securityDeposit;

    @Column(name = "price_negotiable", nullable = false)
    private boolean priceNegotiable;

    @Column(name = "available_from")
    private LocalDate availableFrom;

    /**
     * When a buyer can take possession.
     *
     * <p>Not nullable, unlike the two below: a listing that cannot say whether
     * it is ready to move into would drop out of the possession filter
     * entirely, and every pre-existing row genuinely is ready.
     */
    @Enumerated(EnumType.STRING)
    @Column(name = "possession_status", nullable = false, length = 24)
    private PossessionStatus possessionStatus = PossessionStatus.READY_TO_MOVE;

    /** Rentals only — a sale listing has no tenant. */
    @Enumerated(EnumType.STRING)
    @Column(name = "tenant_preference", length = 16)
    private TenantPreference tenantPreference;

    /** Nullable: many sellers do not know, and a guess is worse than a gap. */
    @Enumerated(EnumType.STRING)
    @Column(name = "facing", length = 16)
    private Facing facing;

    @Column(name = "address_line")
    private String addressLine;

    @Column(name = "city", nullable = false, length = 80)
    private String city;

    @Column(name = "state", nullable = false, length = 80)
    private String state;

    @Column(name = "pincode", length = 12)
    private String pincode;

    @Column(name = "latitude")
    private Double latitude;

    @Column(name = "longitude")
    private Double longitude;

    @Column(name = "rera_id", length = 64)
    private String reraId;

    @Column(name = "verified", nullable = false)
    private boolean verified;

    @Column(name = "verified_at")
    private Instant verifiedAt;

    @Column(name = "view_count", nullable = false)
    private long viewCount;

    @Column(name = "published_at")
    private Instant publishedAt;

    /**
     * When this listing stops being shown unless the owner refreshes it. Stale
     * listings are the commonest complaint about property portals: a flat rented
     * months ago keeps collecting enquiries. An expiry date forces the question.
     */
    @Column(name = "expires_at")
    private Instant expiresAt;

    /** Last time the owner confirmed the listing is still available. */
    @Column(name = "refreshed_at")
    private Instant refreshedAt;

    /** Why the owner took it down, when they said; feeds the seller's own history. */
    @Column(name = "closed_reason", length = 32)
    private String closedReason;

    /** When the listing last left the market (SOLD, RENTED, ARCHIVED, EXPIRED); null while it is not closed. */
    @Column(name = "closed_at")
    private Instant closedAt;

    /**
     * When reports took the listing out of public view for moderation (BE1-11);
     * null otherwise. While set, the seller cannot publish it again: only a
     * moderator's decision (BE1-15) releases it.
     */
    @Column(name = "held_for_review_at")
    private Instant heldForReviewAt;

    /** Why a moderator took the listing down (BE1-15); null otherwise. */
    @Column(name = "takedown_reason", length = 32)
    private String takedownReason;

    /**
     * What a restore goes back to: the status the listing had when a moderator
     * took it down, and its {@link #closedReason} then. Null when it is not taken
     * down, or was before this was recorded.
     */
    @Enumerated(EnumType.STRING)
    @Column(name = "taken_down_from", length = 20)
    private PropertyStatus takenDownFrom;

    @Column(name = "taken_down_closed_reason", length = 32)
    private String takenDownClosedReason;

    /**
     * The permanent public reference in the web URL ({@code /properties/{slug}-{ref}}).
     * Assigned once and never changed: the slug may change with the listing, the
     * ref is what identifies it.
     */
    @Column(name = "public_ref", length = 8)
    private String publicRef;

    /** SimHash of the description for the copied-text check (BE1-18); null under 200 characters. */
    @Column(name = "description_simhash")
    private Long descriptionSimhash;

    /** Whether the street address may be shown publicly (F-27, BE1-16). */
    @Enumerated(EnumType.STRING)
    @Column(name = "address_visibility", nullable = false, length = 8)
    private AddressVisibility addressVisibility = AddressVisibility.PRIVATE;

    /** How the seller wants to be contacted (F-46, BE1-22). */
    @Enumerated(EnumType.STRING)
    @Column(name = "contact_preference", nullable = false, length = 20)
    private ContactPreference contactPreference = ContactPreference.PHONE_AND_ENQUIRY;

    /** The seller opted out of competitors' promoted homes on this listing's page (F-46, BE1-22). */
    @Column(name = "conquest_opt_out", nullable = false)
    private boolean conquestOptOut;

    /*
     * Both collections are batch-fetched rather than joined into the same query
     * as each other. Two collection joins in one select produce a Cartesian
     * product — see PropertyRepository#findByIdWithDetail. BatchSize keeps that
     * from becoming N+1 when several listings are loaded at once, as the
     * reindexer does.
     */

    @ElementCollection(fetch = FetchType.LAZY)
    @CollectionTable(name = "property_amenities", joinColumns = @JoinColumn(name = "property_id"))
    @Enumerated(EnumType.STRING)
    @Column(name = "amenity", nullable = false, length = 32)
    @BatchSize(size = 100)
    private Set<Amenity> amenities = EnumSet.noneOf(Amenity.class);

    @OneToMany(mappedBy = "property", cascade = CascadeType.ALL, orphanRemoval = true, fetch = FetchType.LAZY)
    @OrderBy("position ASC")
    @BatchSize(size = 100)
    private List<PropertyImage> images = new ArrayList<>();

    /**
     * Bumped by any mutation a searcher could notice. Not persisted — it exists
     * only for the lifetime of the transaction that mutated this instance, which
     * is exactly when the service needs to decide whether to enqueue a reindex.
     */
    @jakarta.persistence.Transient
    private boolean searchRelevantVersion;

    /** The statuses in which a listing is off the market and has a {@link #closedAt}. */
    private static final Set<PropertyStatus> CLOSED = EnumSet.of(PropertyStatus.SOLD, PropertyStatus.RENTED,
            PropertyStatus.ARCHIVED, PropertyStatus.EXPIRED);

    protected Property() {
        // for JPA
    }

    public Property(UUID ownerId, String title, ListingType listingType, PropertyType propertyType,
            BigDecimal price, String city, String state) {
        this.ownerId = ownerId;
        this.title = title;
        this.listingType = listingType;
        this.propertyType = propertyType;
        this.price = price;
        this.city = city;
        this.state = state;
    }

    // -- lifecycle -----------------------------------------------------------

    /**
     * Moves the listing into the given status, rejecting transitions the state
     * machine does not allow.
     */
    public void transitionTo(PropertyStatus target) {
        if (!status.canTransitionTo(target)) {
            throw new BadRequestException(
                    "Cannot move a listing from " + status + " to " + target);
        }
        if (status == target) {
            return;
        }
        // The DB enforces this too (ck_properties_published); setting it here
        // means the constraint never actually fires in normal operation.
        if (target == PropertyStatus.ACTIVE && publishedAt == null) {
            publishedAt = Instant.now();
        }
        // Closed time starts when the listing leaves the market (SOLD then
        // ARCHIVED keeps the first time) and is cleared when it comes back (a
        // repost), so it always describes the current close.
        if (!CLOSED.contains(target)) {
            closedAt = null;
        } else if (!CLOSED.contains(status) || closedAt == null) {
            closedAt = Instant.now();
        }
        this.status = target;
        this.searchRelevantVersion = true;
    }

    /**
     * @param activePeriod how long the listing stays live before it must be
     *                     refreshed; decided by the service, not the aggregate
     */
    public void publish(java.time.Duration activePeriod) {
        requireComplete();
        transitionTo(PropertyStatus.ACTIVE);
        Instant now = Instant.now();
        // Only a first publish, or one after the period ran out, starts a new
        // period. Within it (live, back to draft, live again) the expiry and the
        // freshness date stand: otherwise that round trip is a refresh that
        // skips the refresh cooldown.
        if (expiresAt == null || !expiresAt.isAfter(now)) {
            this.refreshedAt = now;
            this.expiresAt = now.plus(activePeriod);
        }
        this.closedReason = null;
    }

    /**
     * The owner confirms the listing is still available. Pushes the expiry out
     * and counts as fresh for ranking — which is why it is rate limited by the
     * service: a refresh button pressed hourly would be a free ranking boost.
     */
    public void refresh(java.time.Duration activePeriod) {
        if (status != PropertyStatus.ACTIVE) {
            throw new BadRequestException("Only a live listing can be refreshed; repost it instead");
        }
        Instant now = Instant.now();
        this.refreshedAt = now;
        this.expiresAt = now.plus(activePeriod);
        this.searchRelevantVersion = true;
    }

    /** The period ran out. Called by the expiry job only. */
    public void expire() {
        transitionTo(PropertyStatus.EXPIRED);
        this.closedReason = "EXPIRED";
    }

    public void close(PropertyStatus target, String reason) {
        transitionTo(target);
        this.closedReason = reason;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public Instant getClosedAt() {
        return closedAt;
    }

    public Instant getHeldForReviewAt() {
        return heldForReviewAt;
    }

    public boolean isHeldForReview() {
        return heldForReviewAt != null;
    }

    /**
     * Takes a live listing out of public view until a moderator looks at it
     * (auto-hide on reports, DEC-15). It goes back to PENDING_REVIEW, which the
     * seller's own state machine never allows from ACTIVE, so this is the only
     * way there. Not a close: {@link #closedAt} stays empty and the public page
     * answers 404, not 410.
     */
    public void holdForReview(Instant at) {
        if (status != PropertyStatus.ACTIVE) {
            throw new IllegalStateException("Only a live listing can be held for review, not " + status);
        }
        this.status = PropertyStatus.PENDING_REVIEW;
        this.heldForReviewAt = at;
        this.searchRelevantVersion = true;
    }

    /** A moderator's decision ends the hold (BE1-15). */
    public void releaseHold() {
        this.heldForReviewAt = null;
    }

    public String getTakedownReason() {
        return takedownReason;
    }

    /**
     * A moderator removes the listing (BE1-15). It is archived with a closed
     * time, so its page answers 410 like any closed listing, and the seller
     * cannot bring it back: ARCHIVED is final for them.
     */
    public void takeDown(String reasonCode, Instant at) {
        if (this.takedownReason == null) { // a second takedown must not record the first one's ARCHIVED
            this.takenDownFrom = statusOnRestore();
            this.takenDownClosedReason = this.closedReason;
        }
        this.status = PropertyStatus.ARCHIVED;
        this.closedReason = "TAKEN_DOWN";
        if (this.closedAt == null) {
            this.closedAt = at;
        }
        this.takedownReason = reasonCode;
        this.heldForReviewAt = null;
        this.searchRelevantVersion = true;
    }

    /**
     * The seller's account was deactivated or deleted (B1-W2-3, BE1-19): the
     * listing is archived for good with a closed time, so a published one
     * answers 410 and search, enquiries and placements let it go. The seller
     * cannot bring it back.
     */
    public void archiveForDisabledSeller(Instant at) {
        this.status = PropertyStatus.ARCHIVED;
        this.closedReason = "SELLER_DISABLED";
        if (this.closedAt == null) {
            this.closedAt = at;
        }
        this.heldForReviewAt = null;
        this.searchRelevantVersion = true;
    }

    /**
     * Where {@link #restore} would put the listing (B1-W2-9). Live if it was live
     * when it was taken down or hidden by reports; otherwise what it was, so a
     * SOLD home does not come back to search. A seller may also close or
     * withdraw a listing while it is hidden, and that stands.
     */
    public PropertyStatus statusOnRestore() {
        if (takedownReason != null) {
            return takenDownFrom == null ? PropertyStatus.ACTIVE : takenDownFrom;
        }
        return isHeldForReview() && status == PropertyStatus.PENDING_REVIEW ? PropertyStatus.ACTIVE : status;
    }

    /**
     * A moderator undoes a takedown or a hold (BE1-15): the listing returns to
     * {@link #statusOnRestore}. One that goes live and whose period ran out
     * meanwhile gets a fresh one, as a repost would.
     */
    public void restore(java.time.Duration activePeriod, Instant at) {
        this.status = statusOnRestore();
        if (!CLOSED.contains(this.status)) {
            this.closedAt = null;
            this.closedReason = null;
        } else if (this.takedownReason != null) {
            this.closedReason = this.takenDownClosedReason; // closedAt still says when it first closed
        }
        this.takedownReason = null;
        this.takenDownFrom = null;
        this.takenDownClosedReason = null;
        this.heldForReviewAt = null;
        if (this.status == PropertyStatus.ACTIVE) {
            if (this.publishedAt == null) {
                this.publishedAt = at;
            }
            if (this.expiresAt == null || !this.expiresAt.isAfter(at)) {
                this.expiresAt = at.plus(activePeriod);
            }
        }
        this.searchRelevantVersion = true;
    }

    public String getPublicRef() {
        return publicRef;
    }

    /**
     * Gives the listing its public reference; a no-op if it has one, since a
     * ref never changes.
     */
    public void assignPublicRef(String ref) {
        if (publicRef == null) {
            this.publicRef = ref;
            this.searchRelevantVersion = true;
        }
    }

    public Instant getRefreshedAt() {
        return refreshedAt;
    }

    public String getClosedReason() {
        return closedReason;
    }

    public void markSold() {
        transitionTo(PropertyStatus.SOLD);
    }

    public void markRented() {
        transitionTo(PropertyStatus.RENTED);
    }

    public void archive() {
        transitionTo(PropertyStatus.ARCHIVED);
    }

    /**
     * Submits a draft for review. The listing must already be complete: a
     * draft that cannot be published has nothing to review, and finding out
     * only at the last step left sellers with listings stuck "in review" (PM-7).
     */
    public void submitForReview() {
        if (status != PropertyStatus.PENDING_REVIEW) {
            requireComplete(List.of());
        }
        transitionTo(PropertyStatus.PENDING_REVIEW);
    }

    /**
     * A listing must be good enough to show a stranger before it can go live.
     * Enforced on submission and publish rather than on save, so drafts can be
     * saved half-finished.
     */
    private void requireComplete() {
        requireComplete(List.of());
    }

    /**
     * @param more problems the caller found that the aggregate cannot see on
     *             its own (coordinates outside the city, say), reported in the
     *             same answer
     * @throws ValidationException listing every problem, not just the first
     */
    public void requireComplete(List<Completeness> more) {
        List<Completeness> problems = new ArrayList<>(completenessProblems());
        problems.addAll(more);
        if (problems.isEmpty()) {
            return;
        }
        String needs = problems.stream().map(Completeness::need).distinct()
                .collect(java.util.stream.Collectors.joining(", "));
        throw new ValidationException("This listing is not ready to publish yet. It needs " + needs + ".",
                problems.stream().map(p -> new ApiException.FieldError(p.field(), p.message())).toList());
    }

    /** Everything missing before this listing could be published, in form order. */
    public List<Completeness> completenessProblems() {
        List<Completeness> problems = new ArrayList<>();
        if (price == null || price.signum() <= 0) {
            problems.add(new Completeness("price", "must be above zero", "a price above zero"));
        }
        if (latitude == null) {
            problems.add(new Completeness("latitude", "is required to publish", "coordinates"));
        }
        if (longitude == null) {
            problems.add(new Completeness("longitude", "is required to publish", "coordinates"));
        }
        if (images.isEmpty()) {
            problems.add(new Completeness("images", "needs at least one photo", "at least one photo"));
        }
        if (!propertyType.isLand() && !propertyType.isCommercial() && bedrooms == null) {
            problems.add(new Completeness("bedrooms", "is required for a residential listing", "a bedroom count"));
        }
        return problems;
    }

    /**
     * One reason a listing cannot be published.
     *
     * @param field   the request field to fix
     * @param message what is wrong with it, for that field
     * @param need    the same, as a phrase in the combined sentence
     */
    public record Completeness(String field, String message, String need) {
    }

    public void verify() {
        this.verified = true;
        this.verifiedAt = Instant.now();
        this.searchRelevantVersion = true;
    }

    // -- mutations -----------------------------------------------------------

    public void updateBasics(String title, String description, PropertyType propertyType, ListingType listingType) {
        this.searchRelevantVersion |= !Objects.equals(this.title, title)
                || this.propertyType != propertyType
                || this.listingType != listingType;
        this.title = title;
        this.description = description;
        this.propertyType = propertyType;
        this.listingType = listingType;
    }

    /**
     * @return the price this listing carried before the call, or empty when it
     *         did not change. The caller writes the history row; keeping that
     *         out of here stops the aggregate from needing a repository.
     */
    public java.util.Optional<BigDecimal> updatePricing(BigDecimal price, BigDecimal maintenanceMonthly,
            BigDecimal securityDeposit, boolean priceNegotiable) {
        boolean changed = this.price == null || this.price.compareTo(price) != 0;
        BigDecimal previous = this.price;
        this.searchRelevantVersion |= changed;
        this.price = price;
        this.maintenanceMonthly = maintenanceMonthly;
        this.securityDeposit = securityDeposit;
        this.priceNegotiable = priceNegotiable;
        return changed ? java.util.Optional.ofNullable(previous) : java.util.Optional.empty();
    }

    /** Listing attributes buyers filter on but sellers often leave blank. */
    public void updateAttributes(PossessionStatus possessionStatus, TenantPreference tenantPreference,
            Facing facing) {
        this.searchRelevantVersion |= this.possessionStatus != possessionStatus
                || this.tenantPreference != tenantPreference
                || this.facing != facing;
        this.possessionStatus = possessionStatus == null ? PossessionStatus.READY_TO_MOVE : possessionStatus;
        // Only rentals have a tenant, so a preference on a sale listing is
        // dropped rather than stored to confuse a filter later.
        this.tenantPreference = this.listingType == ListingType.RENT ? tenantPreference : null;
        this.facing = facing;
    }

    public PossessionStatus getPossessionStatus() {
        return possessionStatus;
    }

    public TenantPreference getTenantPreference() {
        return tenantPreference;
    }

    public Facing getFacing() {
        return facing;
    }

    /** RERA registration is the closest thing to a regulator-backed credential. */
    public boolean isReraApproved() {
        return reraId != null && !reraId.isBlank();
    }

    public void updateLayout(Short bedrooms, Short bathrooms, Short balconies, Furnishing furnishing,
            Integer carpetAreaSqft, Integer builtUpAreaSqft, Short floorNumber, Short totalFloors, Short ageYears) {
        if (floorNumber != null && totalFloors != null && floorNumber > totalFloors) {
            throw new BadRequestException("Floor number cannot be above the building's total floors");
        }
        this.searchRelevantVersion = true;
        this.bedrooms = bedrooms;
        this.bathrooms = bathrooms;
        this.balconies = balconies;
        this.furnishing = furnishing;
        this.carpetAreaSqft = carpetAreaSqft;
        this.builtUpAreaSqft = builtUpAreaSqft;
        this.floorNumber = floorNumber;
        this.totalFloors = totalFloors;
        this.ageYears = ageYears;
    }

    public void updateLocation(Locality locality, String addressLine, String city, String state, String pincode,
            Double latitude, Double longitude) {
        this.searchRelevantVersion = true;
        this.locality = locality;
        this.addressLine = addressLine;
        this.city = city;
        this.state = state;
        this.pincode = pincode;
        this.latitude = latitude;
        this.longitude = longitude;
    }

    public void replaceAmenities(Set<Amenity> replacement) {
        Set<Amenity> next = replacement.isEmpty() ? EnumSet.noneOf(Amenity.class) : EnumSet.copyOf(replacement);
        this.searchRelevantVersion |= !this.amenities.equals(next);
        this.amenities = next;
    }

    /**
     * Swaps the whole photo set. Positions are reassigned densely from zero so the
     * {@code uq_property_images_position} constraint can never be violated by a
     * caller sending sparse or duplicated positions.
     *
     * <p>The new rows are inserted before the old ones are deleted (Hibernate
     * flushes inserts first), so for a moment two rows share a position. The
     * constraint is deferred to commit for exactly that reason (V4).
     */
    public void replaceImages(List<PropertyImage> replacement) {
        this.images.clear();
        short position = 0;
        for (PropertyImage image : replacement) {
            image.setProperty(this);
            image.setPosition(position++);
            this.images.add(image);
        }
        this.searchRelevantVersion = true;
    }

    public void addImage(PropertyImage image) {
        image.setProperty(this);
        image.setPosition((short) this.images.size());
        this.images.add(image);
        this.searchRelevantVersion = true;
    }

    /**
     * Applies an aggregated view delta drained from Redis.
     *
     * <p>Deliberately does <em>not</em> set {@link #searchRelevantVersion}: view
     * counts change constantly and reindexing on every increment would swamp the
     * pipeline for a signal that only matters in aggregate.
     */
    public void applyViewDelta(long delta) {
        if (delta > 0) {
            this.viewCount += delta;
        }
    }

    // -- derived -------------------------------------------------------------

    /** Effective area, preferring carpet area, which is what buyers actually compare. */
    public Integer effectiveAreaSqft() {
        return carpetAreaSqft != null ? carpetAreaSqft : builtUpAreaSqft;
    }

    public BigDecimal pricePerSqft() {
        Integer area = effectiveAreaSqft();
        if (area == null || area <= 0 || price == null) {
            return null;
        }
        return price.divide(BigDecimal.valueOf(area), 2, RoundingMode.HALF_UP);
    }

    public PropertyImage coverImage() {
        return images.stream().min(Comparator.comparingInt(PropertyImage::getPosition)).orElse(null);
    }

    public boolean isOwnedBy(UUID userId) {
        return ownerId != null && ownerId.equals(userId);
    }

    public boolean needsReindex() {
        return searchRelevantVersion;
    }

    // -- accessors -----------------------------------------------------------

    public UUID getId() {
        return id;
    }

    public UUID getOwnerId() {
        return ownerId;
    }

    public Locality getLocality() {
        return locality;
    }

    public String getTitle() {
        return title;
    }

    public String getDescription() {
        return description;
    }

    public ListingType getListingType() {
        return listingType;
    }

    public PropertyType getPropertyType() {
        return propertyType;
    }

    public PropertyStatus getStatus() {
        return status;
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

    public Furnishing getFurnishing() {
        return furnishing;
    }

    public Integer getCarpetAreaSqft() {
        return carpetAreaSqft;
    }

    public Integer getBuiltUpAreaSqft() {
        return builtUpAreaSqft;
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

    public BigDecimal getPrice() {
        return price;
    }

    public BigDecimal getMaintenanceMonthly() {
        return maintenanceMonthly;
    }

    public BigDecimal getSecurityDeposit() {
        return securityDeposit;
    }

    public boolean isPriceNegotiable() {
        return priceNegotiable;
    }

    public LocalDate getAvailableFrom() {
        return availableFrom;
    }

    public void setAvailableFrom(LocalDate availableFrom) {
        this.availableFrom = availableFrom;
    }

    public String getAddressLine() {
        return addressLine;
    }

    public String getCity() {
        return city;
    }

    public String getState() {
        return state;
    }

    public String getPincode() {
        return pincode;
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

    public void setReraId(String reraId) {
        this.reraId = reraId;
    }

    public Long getDescriptionSimhash() {
        return descriptionSimhash;
    }

    public void setDescriptionSimhash(Long descriptionSimhash) {
        this.descriptionSimhash = descriptionSimhash;
    }

    public AddressVisibility getAddressVisibility() {
        return addressVisibility;
    }

    /** Snapshot consumers hold the public projection, so a change here is one they must see. */
    public void setAddressVisibility(AddressVisibility addressVisibility) {
        AddressVisibility next = Objects.requireNonNull(addressVisibility, "addressVisibility");
        this.searchRelevantVersion |= this.addressVisibility != next;
        this.addressVisibility = next;
    }

    public ContactPreference getContactPreference() {
        return contactPreference;
    }

    public boolean isConquestOptOut() {
        return conquestOptOut;
    }

    /** Both travel in the snapshot (search serves the rails from it), so a change is one consumers must see. */
    public void setContactSettings(ContactPreference contactPreference, boolean conquestOptOut) {
        ContactPreference next = Objects.requireNonNull(contactPreference, "contactPreference");
        this.searchRelevantVersion |= this.contactPreference != next || this.conquestOptOut != conquestOptOut;
        this.contactPreference = next;
        this.conquestOptOut = conquestOptOut;
    }

    public boolean isVerified() {
        return verified;
    }

    public Instant getVerifiedAt() {
        return verifiedAt;
    }

    public long getViewCount() {
        return viewCount;
    }

    public Instant getPublishedAt() {
        return publishedAt;
    }

    public Set<Amenity> getAmenities() {
        return amenities;
    }

    public List<PropertyImage> getImages() {
        return images;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof Property property) || id == null) {
            return false;
        }
        return id.equals(property.id);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(id);
    }
}
