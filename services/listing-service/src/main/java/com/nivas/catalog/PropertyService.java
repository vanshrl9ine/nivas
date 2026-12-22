package com.nivas.catalog;

import com.nivas.contracts.listing.*;
import java.time.Clock;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.catalog.domain.Locality;
import com.nivas.catalog.domain.Property;
import com.nivas.catalog.domain.PropertyPriceChange;
import com.nivas.catalog.lifecycle.ListingExpiryNotices;
import com.nivas.catalog.dto.PropertyDtos.OwnerListingResponse;
import com.nivas.catalog.dto.PropertyDtos.PropertyDetailResponse;
import com.nivas.catalog.dto.PropertyDtos.UpsertPropertyRequest;
import com.nivas.catalog.snapshot.ListingQuality;
import com.nivas.catalog.snapshot.ListingSnapshots;
import com.nivas.common.exception.ApiException;
import com.nivas.common.exception.ValidationException;
import com.nivas.common.PageResponse;
import com.nivas.common.exception.BadRequestException;
import com.nivas.common.exception.ConflictException;
import com.nivas.common.exception.ForbiddenException;
import com.nivas.common.exception.NotFoundException;
import com.nivas.config.CacheNames;
import com.nivas.config.ListingProperties;
import com.nivas.contracts.identity.Role;
import com.nivas.contracts.listing.Amenity;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.place.PlaceDirectory;
import com.nivas.security.AppUserPrincipal;
import com.nivas.moderation.checks.RestoreBlocked;
import com.nivas.seller.ListingQuota;
import com.nivas.seller.PlanLimitReached;
import com.nivas.seller.SellerDisabled;
import com.nivas.seller.SellerProfileRepository;

/**
 * The write side of the catalogue.
 *
 * <p>Every mutating method has the same shape: load, change through the
 * aggregate's own methods, {@code saveAndFlush}, then record a full
 * {@link com.nivas.contracts.events.ListingSnapshot} in the outbox <em>in the
 * same transaction</em>. The flush comes first so the snapshot carries the
 * version the database actually committed.
 *
 * <p>Unlike the monolith, every decision here is made from data this service
 * owns: the owner is an id, the publish quota comes from the local entitlement
 * replica, and the owner's display name from the local profile replica. A
 * monetization or identity outage cannot stop a seller from editing a listing.
 */
@Service
public class PropertyService {

    private static final Logger log = LoggerFactory.getLogger(PropertyService.class);

    /** How far a listing may sit from its city's nearest known locality (PM-21). */
    static final int MAX_KM_FROM_CITY = 60;

    private final PropertyRepository propertyRepository;
    private final PropertyPriceChangeRepository priceChanges;
    private final LocalityRepository localityRepository;
    private final SellerProfileRepository sellers;
    private final ListingQuota quota;
    private final ListingSnapshots snapshots;
    private final ListingProperties settings;
    private final ListingExpiryNotices expiryNotices;
    private final Clock clock;
    private final PlaceDirectory places;
    private final com.nivas.media.MediaAttachments attachments;
    private final com.nivas.moderation.ListingFlags flags;
    private final org.springframework.cache.CacheManager cacheManager;
    private final com.nivas.media.ListingMedia listingMedia;
    private final ProjectRera projectRera;
    private final com.nivas.analytics.MeasurementProtocolSender gaListingPublished;
    private final com.nivas.moderation.checks.PublishChecks publishChecks;

    public PropertyService(PropertyRepository propertyRepository, PropertyPriceChangeRepository priceChanges,
            LocalityRepository localityRepository, SellerProfileRepository sellers, ListingQuota quota,
            ListingSnapshots snapshots, ListingProperties settings, ListingExpiryNotices expiryNotices,
            Clock clock, PlaceDirectory places, com.nivas.media.MediaAttachments attachments,
            com.nivas.moderation.ListingFlags flags, org.springframework.cache.CacheManager cacheManager,
            com.nivas.media.ListingMedia listingMedia, ProjectRera projectRera,
            com.nivas.analytics.MeasurementProtocolSender gaListingPublished,
            com.nivas.moderation.checks.PublishChecks publishChecks) {
        this.propertyRepository = propertyRepository;
        this.priceChanges = priceChanges;
        this.localityRepository = localityRepository;
        this.sellers = sellers;
        this.quota = quota;
        this.snapshots = snapshots;
        this.settings = settings;
        this.expiryNotices = expiryNotices;
        this.clock = clock;
        this.places = places;
        this.attachments = attachments;
        this.flags = flags;
        this.cacheManager = cacheManager;
        this.listingMedia = listingMedia;
        this.projectRera = projectRera;
        this.gaListingPublished = gaListingPublished;
        this.publishChecks = publishChecks;
    }

    // -- reads ---------------------------------------------------------------

    /**
     * The public detail payload, cached. Invalidated explicitly on every write
     * below rather than left to the TTL.
     */
    @Cacheable(cacheNames = CacheNames.PROPERTY_DETAIL, key = "#propertyId")
    @Transactional(readOnly = true)
    public PropertyDetailResponse getPublicDetail(UUID propertyId) {
        Property property = load(propertyId);
        // A draft or archived listing must not be readable just because someone
        // guessed its id.
        if (!property.getStatus().isSearchable()) {
            throw NotFoundException.of("Listing", propertyId);
        }
        return PropertyDetailResponse.from(property, sellers.findById(property.getOwnerId()).orElse(null),
                ListingSlugs.identity(property, places), true);
    }

    /** Who a view beacon is about: an ACTIVE listing's owner and city. */
    public record ViewTarget(UUID ownerId, String city) {
    }

    /** @throws ListingNotFoundException unless the listing is live */
    @Transactional(readOnly = true)
    public ViewTarget viewTarget(UUID propertyId) {
        return propertyRepository.findViewTargetById(propertyId)
                .filter(target -> target.getStatus() == PropertyStatus.ACTIVE)
                .map(target -> new ViewTarget(target.getOwnerId(), target.getCity()))
                .orElseThrow(() -> new ListingNotFoundException("Listing was not found"));
    }

    /** Whether the caller owns the listing, whatever its status. */
    @Transactional(readOnly = true)
    public boolean isOwnedBy(UUID propertyId, UUID userId) {
        return propertyRepository.findViewTargetById(propertyId)
                .map(target -> target.getOwnerId().equals(userId))
                .orElseThrow(() -> new ListingNotFoundException("Listing was not found"));
    }

    /** The owner's own view, which unlike the public one includes drafts. */
    @Transactional(readOnly = true)
    public PropertyDetailResponse getForOwner(UUID propertyId, AppUserPrincipal principal) {
        Property property = load(propertyId);
        requireCanManage(property, principal);
        return detail(property);
    }

    @Transactional(readOnly = true)
    public PageResponse<OwnerListingResponse> listMine(UUID ownerId, PropertyStatus status, Pageable pageable) {
        Page<Property> page = status == null
                ? propertyRepository.findByOwnerId(ownerId, pageable)
                : propertyRepository.findByOwnerIdAndStatus(ownerId, status, pageable);
        return PageResponse.from(page, property -> OwnerListingResponse.from(property,
                ListingSlugs.identity(property, places)));
    }

    /** Score plus the concrete fixes that would raise it, for the seller dashboard. */
    @Transactional(readOnly = true)
    public ListingQuality.Result quality(UUID propertyId, AppUserPrincipal principal) {
        Property property = load(propertyId);
        requireCanManage(property, principal);
        // The owner's phone, from the user replica (DEC-112 d).
        boolean phoneVerified = sellers.findById(property.getOwnerId())
                .map(com.nivas.seller.SellerProfile::isPhoneVerified).orElse(false);
        return ListingQuality.assess(property, phoneVerified);
    }

    // -- writes --------------------------------------------------------------

    @Transactional
    public PropertyDetailResponse create(UpsertPropertyRequest request, AppUserPrincipal principal) {
        requireConsistentAreas(request);
        PlaceDirectory.City city = requireKnownCity(request);
        Property property = new Property(principal.getId(), request.title().trim(), request.listingType(),
                request.propertyType(), request.price(), city.name(), city.state());
        apply(property, request, city, principal);
        assignRef(property);
        Property saved = propertyRepository.saveAndFlush(property);
        attachments.attached(saved);
        // F-26 check 4: the request is where a confirmation travels (BE1-18).
        checkPrice(saved, city, request);
        // BE1-20: listing_published goes to GA server-side once it is first published.
        gaListingPublished.remember(saved.getId(),
                request.analytics() == null ? null : request.analytics().gaClientId());

        log.info("Created listing {} for owner {}", saved.getId(), principal.getId());
        // A DRAFT is still published as a snapshot: analytics counts drafts, and
        // search simply drops anything that is not searchable.
        snapshots.publish(saved);
        return detail(saved);
    }

    @Transactional
    @CacheEvict(cacheNames = CacheNames.PROPERTY_DETAIL, key = "#propertyId")
    public PropertyDetailResponse update(UUID propertyId, UpsertPropertyRequest request,
            AppUserPrincipal principal) {
        requireConsistentAreas(request);
        Property property = load(propertyId);
        requireCanManage(property, principal);
        PlaceDirectory.City city = requireKnownCity(request);
        boolean live = property.getStatus() == PropertyStatus.ACTIVE;
        List<Object> compared = priceComparison(property);
        apply(property, request, city, principal);
        assignRef(property);
        propertyRepository.saveAndFlush(property);
        attachments.attached(property);
        if (live) {
            // F-26: an edit of a live listing passes the same checks as publishing.
            // A refusal rolls the whole edit back, so the live version stands.
            publishChecks.requireAllowed(property);
            publishChecks.flagCopies(property, clock.instant());
        }
        if (!compared.equals(priceComparison(property))) {
            checkPrice(property, city, request);
        }

        // Only emit when something another service could see changed — the
        // aggregate tracks that itself, so a no-op save is free.
        if (property.needsReindex()) {
            snapshots.publish(property);
        }
        return detail(property);
    }

    @Transactional
    @CacheEvict(cacheNames = CacheNames.PROPERTY_DETAIL, key = "#propertyId")
    public PropertyDetailResponse changeStatus(UUID propertyId, PropertyStatus target, String reason,
            AppUserPrincipal principal) {
        Property property = load(propertyId);
        requireCanManage(property, principal);

        if (target == PropertyStatus.ACTIVE && property.getStatus() == PropertyStatus.ACTIVE) {
            // Publishing again would reset the expiry and the freshness date,
            // which is a refresh that skips the refresh cooldown.
            throw new ConflictException("This listing is already live; use Refresh to keep it at the top");
        } else if (target == PropertyStatus.ACTIVE) {
            goLive(property);
        } else if (target == PropertyStatus.EXPIRED) {
            throw new BadRequestException("Listings expire on their own; archive it instead");
        } else if (target == PropertyStatus.PENDING_REVIEW && property.getStatus() != PropertyStatus.PENDING_REVIEW) {
            if (!property.getStatus().canTransitionTo(target)) {
                property.transitionTo(target); // the state machine's own message
            }
            quota.requireEnabled(property.getOwnerId());
            property.requireComplete(locationProblems(property));
            publishChecks.requireAllowed(property);
            property.submitForReview();
        } else {
            property.close(target, reason);
        }
        return saveAndPublish(property);
    }

    /**
     * Brings an EXPIRED listing back in one step, straight to live, with all its
     * details, photos and price history intact. It was already reviewed when it
     * was first published, so it does not go through review again. The commonest
     * reason a seller re-enters a listing from scratch is that the old one
     * lapsed; this makes that unnecessary.
     */
    @Transactional
    @CacheEvict(cacheNames = CacheNames.PROPERTY_DETAIL, key = "#propertyId")
    public PropertyDetailResponse repost(UUID propertyId, AppUserPrincipal principal) {
        Property property = load(propertyId);
        requireCanManage(property, principal);
        if (property.getStatus() != PropertyStatus.EXPIRED) {
            throw new BadRequestException("Only an expired listing can be reposted");
        }
        goLive(property);
        return saveAndPublish(property);
    }

    /**
     * "Still available": extends the expiry and marks the listing fresh. Limited
     * to once per cooldown, because freshness is a ranking signal.
     */
    @Transactional
    @CacheEvict(cacheNames = CacheNames.PROPERTY_DETAIL, key = "#propertyId")
    public PropertyDetailResponse refresh(UUID propertyId, AppUserPrincipal principal) {
        Property property = load(propertyId);
        requireCanManage(property, principal);
        if (property.getRefreshedAt() != null
                && property.getRefreshedAt().plus(settings.refreshCooldown()).isAfter(clock.instant())) {
            java.time.Duration wait = java.time.Duration.between(clock.instant(),
                    property.getRefreshedAt().plus(settings.refreshCooldown()));
            long hours = Math.max(1, (wait.toMinutes() + 59) / 60);
            throw new ConflictException("This listing was refreshed or published recently. You can refresh it again in "
                    + hours + (hours == 1 ? " hour." : " hours."));
        }
        property.refresh(settings.activePeriod());
        return saveAndPublish(property);
    }

    @Transactional
    @CacheEvict(cacheNames = CacheNames.PROPERTY_DETAIL, key = "#propertyId")
    public void archive(UUID propertyId, String reason, AppUserPrincipal principal) {
        Property property = load(propertyId);
        requireCanManage(property, principal);
        property.close(PropertyStatus.ARCHIVED, reason);
        saveAndPublish(property);
    }

    /** Admin-only: marks a listing as checked by a human. */
    @Transactional
    @CacheEvict(cacheNames = CacheNames.PROPERTY_DETAIL, key = "#propertyId")
    public PropertyDetailResponse verify(UUID propertyId) {
        Property property = load(propertyId);
        property.verify();
        return saveAndPublish(property);
    }

    /**
     * Applies a moderator's change to a listing inside the caller's
     * transaction (BE1-15): saved, published to search and evicted from the
     * public cache like any other status change.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    @CacheEvict(cacheNames = CacheNames.PROPERTY_DETAIL, key = "#property.id")
    public void moderate(Property property, java.util.function.Consumer<Property> change) {
        change.accept(property);
        saveAndPublish(property);
    }

    /**
     * A moderator undoes a takedown or a hold (B1-W2-9). The listing returns to
     * what it was; if that is live, it passes the checks a publish does first.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    @CacheEvict(cacheNames = CacheNames.PROPERTY_DETAIL, key = "#property.id")
    public void restore(Property property) {
        if (property.statusOnRestore() == PropertyStatus.ACTIVE) {
            requireFitToRestore(property);
        }
        property.restore(settings.activePeriod(), clock.instant());
        saveAndPublish(property);
    }

    /**
     * B1-W3-1: a held or taken-down listing can still be edited by its seller.
     *
     * @throws RestoreBlocked 409 naming the failed checks
     */
    private void requireFitToRestore(Property property) {
        try {
            quota.requireEnabled(property.getOwnerId());
        } catch (SellerDisabled e) {
            throw new RestoreBlocked(List.of(new ApiException.FieldError("listing", e.getCode(),
                    "The seller's account is deactivated, so this listing cannot go back on the site.")));
        }
        try {
            publishChecks.requireAllowed(property);
            property.requireComplete(locationProblems(property));
            projectRera.require(property.getListingType(), property.getPossessionStatus(), property.getState(),
                    property.getReraId());
        } catch (ValidationException e) {
            throw new RestoreBlocked(e.getErrors());
        }
        // A held listing never gave up its place in the plan (ListingQuota), so only a takedown has to find one.
        if (property.getTakedownReason() != null) {
            try {
                quota.requireCapacity(property.getOwnerId());
            } catch (PlanLimitReached e) {
                throw new RestoreBlocked(List.of(new ApiException.FieldError("listing", e.getCode(),
                        "The seller's plan is full. They need to close another listing first.")));
            }
        }
    }

    /**
     * Hides a live listing pending moderation, inside the caller's transaction
     * (report auto-hide, BE1-11). The snapshot tells search to drop it.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    @CacheEvict(cacheNames = CacheNames.PROPERTY_DETAIL, key = "#property.id")
    public void holdForReview(Property property) {
        property.holdForReview(clock.instant());
        saveAndPublish(property);
    }

    /** Listing states a deactivated seller's listings are archived from: live, held, drafts. */
    static final java.util.Set<PropertyStatus> OPEN_STATES = java.util.EnumSet.of(PropertyStatus.ACTIVE,
            PropertyStatus.PENDING_REVIEW, PropertyStatus.DRAFT);

    /**
     * A seller's account was deactivated or deleted (B1-W2-3, BE1-19): every
     * open listing of theirs is archived in the caller's transaction, each with
     * its snapshot, so search drops it, lead-service refuses enquiries and
     * monetization releases its placements; SEO detail answers 410.
     *
     * @return how many listings were archived
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public int archiveAllOf(UUID ownerId) {
        // A publish in flight finishes first, and its listing is found below; a later one sees the seller disabled.
        quota.lock(ownerId);
        List<Property> open = propertyRepository.lockByOwnerIdAndStatusIn(ownerId, OPEN_STATES);
        java.time.Instant now = clock.instant();
        org.springframework.cache.Cache details = cacheManager.getCache(CacheNames.PROPERTY_DETAIL);
        for (Property property : open) {
            property.archiveForDisabledSeller(now);
            saveAndPublish(property);
            // Their photos stop being shown with it and are deleted after the grace period (B1-W2-6).
            listingMedia.release(property.getId(), false);
            if (details != null) {
                details.evict(property.getId());
            }
        }
        return open.size();
    }

    /**
     * Called by {@link com.nivas.catalog.lifecycle.ListingExpiryJob}, one
     * listing per call so a failure cannot roll back a whole batch.
     */
    @Transactional
    @CacheEvict(cacheNames = CacheNames.PROPERTY_DETAIL, key = "#propertyId")
    public boolean expire(UUID propertyId) {
        Property property = propertyRepository.findByIdWithDetail(propertyId).orElse(null);
        if (property == null || property.getStatus() != PropertyStatus.ACTIVE
                || property.getExpiresAt() == null || property.getExpiresAt().isAfter(clock.instant())) {
            return false; // refreshed or closed since the job picked it
        }
        java.time.Instant expiredAt = property.getExpiresAt();
        property.expire();
        saveAndPublish(property);
        expiryNotices.expired(property, expiredAt);
        return true;
    }

    // -- internals -----------------------------------------------------------

    /**
     * The quota gate, then publish. Checked only when the listing is not
     * already live: re-publishing something ACTIVE must not count twice. Placed
     * before publish() so a seller over quota is told why, rather than handed a
     * completeness error about a listing that is complete.
     */
    private void goLive(Property property) {
        if (property.getTakedownReason() != null) {
            throw new ConflictException("A moderator removed this listing. You can appeal the decision.");
        }
        if (property.isHeldForReview()) {
            throw new ConflictException("Visitors reported this listing, so it is hidden while our team reviews it. "
                    + "We will tell you the outcome.");
        }
        quota.requireEnabled(property.getOwnerId());
        // F-26 (BE1-18): a refused text or a copy of a live listing is the reason
        // to give, ahead of any quota message.
        publishChecks.requireAllowed(property);
        if (property.getStatus() != PropertyStatus.ACTIVE) {
            quota.requireCapacity(property.getOwnerId());
        }
        // A seller's first ever listing goes live and into the NEW_SELLERS queue (BE1-15).
        boolean firstFromSeller = property.getPublishedAt() == null
                && !propertyRepository.existsByOwnerIdAndPublishedAtIsNotNull(property.getOwnerId());
        property.requireComplete(locationProblems(property));
        // A listing saved before the state needed a project RERA id does not go live without one.
        projectRera.require(property.getListingType(), property.getPossessionStatus(), property.getState(),
                property.getReraId());
        boolean firstPublish = property.getPublishedAt() == null;
        property.publish(settings.activePeriod());
        publishChecks.flagCopies(property, clock.instant());
        if (firstPublish && property.getId() != null) {
            // BE1-19: the seller hears that it is live, once per listing.
            assignRef(property);
            ListingSlugs.Identity identity = ListingSlugs.identity(property, places);
            expiryNotices.live(property, identity.ref() == null ? null
                    : "/properties/" + identity.slug() + "-" + identity.ref());
        }
        // No plan grants the verified badge any more (DEC-05); only an admin's verify sets it.
        if (firstFromSeller && property.getId() != null) {
            flags.newSeller(property.getId(), clock.instant());
        }
    }

    /**
     * Coordinates more than {@link #MAX_KM_FROM_CITY} from every known locality
     * of the listing's city put a Mumbai flat on Bengaluru's map, and into
     * Bengaluru's radius searches (PM-21). A city with no known localities
     * cannot be checked, so it is not.
     */
    private List<Property.Completeness> locationProblems(Property property) {
        if (property.getLatitude() == null || property.getLongitude() == null) {
            return List.of(); // reported as missing by the aggregate itself
        }
        List<Locality> known = localityRepository.findByCityIgnoreCaseOrderByNameAsc(property.getCity()).stream()
                .filter(l -> l.getLatitude() != null && l.getLongitude() != null)
                .toList();
        if (known.isEmpty()) {
            return List.of();
        }
        boolean near = known.stream().anyMatch(l -> distanceKm(property.getLatitude(), property.getLongitude(),
                l.getLatitude(), l.getLongitude()) <= MAX_KM_FROM_CITY);
        if (near) {
            return List.of();
        }
        String message = "is more than %d km from %s".formatted(MAX_KM_FROM_CITY, property.getCity());
        return List.of(new Property.Completeness("latitude", message,
                "coordinates in " + property.getCity() + " (these are more than " + MAX_KM_FROM_CITY
                        + " km from it)"));
    }

    /** Great-circle distance; plenty accurate at city scale. */
    static double distanceKm(double lat1, double lon1, double lat2, double lon2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2) + Math.cos(Math.toRadians(lat1))
                * Math.cos(Math.toRadians(lat2)) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 6371.0 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    private PropertyDetailResponse saveAndPublish(Property property) {
        assignRef(property);
        propertyRepository.saveAndFlush(property);
        snapshots.publish(property);
        log.info("Listing {} is now {} (v{})", property.getId(), property.getStatus(), property.getVersion());
        return detail(property);
    }

    private Property load(UUID propertyId) {
        return propertyRepository.findByIdWithDetail(propertyId)
                .orElseThrow(() -> NotFoundException.of("Listing", propertyId));
    }

    private PropertyDetailResponse detail(Property property) {
        return PropertyDetailResponse.from(property, sellers.findById(property.getOwnerId()).orElse(null),
                ListingSlugs.identity(property, places));
    }

    /**
     * A new listing gets its permanent ref here. One created before refs gets
     * its own on its next write, if the backfill has not reached it yet.
     */
    private void assignRef(Property property) {
        if (property.getPublicRef() == null) {
            property.assignPublicRef(ListingRefs.unused(propertyRepository::existsByPublicRef));
        }
    }

    /**
     * {@code city} must name an active registry city, by name, slug or alias in
     * any case; the listing stores the canonical name and the registry's state.
     * Free text here is how the index came to hold "Bengaluru" and "bengaluru"
     * side by side, and test cities in production.
     */
    private PlaceDirectory.City requireKnownCity(UpsertPropertyRequest request) {
        return places.findActiveCity(request.city()).orElseThrow(() -> new ValidationException(
                "Choose a city from the list",
                List.of(new ApiException.FieldError("city", "unknown_city", "is not a city we list yet"))));
    }

    private boolean inCity(Locality locality, PlaceDirectory.City city) {
        if (locality.getCityId() != null) {
            return locality.getCityId().equals(city.id());
        }
        return places.findActiveCity(locality.getCity()).map(PlaceDirectory.City::id)
                .filter(id -> id.equals(city.id())).isPresent();
    }

    /** Built-up area includes the carpet area, so it cannot be smaller. */
    static void requireConsistentAreas(UpsertPropertyRequest request) {
        if (request.carpetAreaSqft() != null && request.builtUpAreaSqft() != null
                && request.builtUpAreaSqft() < request.carpetAreaSqft()) {
            throw new ValidationException("Built-up area cannot be smaller than the carpet area",
                    List.of(new ApiException.FieldError("builtUpAreaSqft",
                            "must be at least the carpet area (" + request.carpetAreaSqft() + " sq ft)")));
        }
    }

    private void apply(Property property, UpsertPropertyRequest request, PlaceDirectory.City city,
            AppUserPrincipal principal) {
        quota.requireEnabled(principal.getId()); // the writer, not the owner: an admin may still edit the listing
        property.updateBasics(request.title().trim(), request.description(),
                request.propertyType(), request.listingType());

        // The price log is written here so the aggregate stays free of
        // repositories. Same transaction as the price change, so they agree.
        property.updatePricing(request.price(), request.maintenanceMonthly(),
                        request.securityDeposit(), request.priceNegotiable())
                .ifPresent(previous -> priceChanges.save(
                        new PropertyPriceChange(property.getId(), previous, request.price())));

        property.updateLayout(request.bedrooms(), request.bathrooms(), request.balconies(),
                request.furnishing(), request.carpetAreaSqft(), request.builtUpAreaSqft(),
                request.floorNumber(), request.totalFloors(), request.ageYears());

        Locality locality = request.localityId() == null ? null
                : localityRepository.findById(request.localityId())
                        .orElseThrow(() -> NotFoundException.of("Locality", request.localityId()));
        if (locality != null && !inCity(locality, city)) {
            // A Bandra locality on a Bengaluru listing breaks its locality link, the
            // facet counts, locality promotions and the sitemap buckets (B1-W1-3).
            throw new ValidationException("Choose a locality in " + city.name(),
                    List.of(new ApiException.FieldError("localityId", "locality_city_mismatch",
                            "is not in " + city.name())));
        }

        if (!city.acceptsPincode(request.pincode())) {
            // F-14: a Bengaluru listing with a Gujarat PIN code is a typo or the wrong city.
            throw new ValidationException("The PIN code is not in " + city.name(),
                    List.of(new ApiException.FieldError("pincode", "pincode_city_mismatch",
                            "is not a " + city.name() + " PIN code (they start with "
                                    + String.join(", ", city.pincodePrefixes()) + ")")));
        }
        // F-14: no pin dropped on the map means the locality's centre, so the
        // listing still shows on the map and in radius searches.
        Double latitude = request.latitude();
        Double longitude = request.longitude();
        if ((latitude == null || longitude == null) && locality != null && locality.getLatitude() != null
                && locality.getLongitude() != null) {
            latitude = locality.getLatitude();
            longitude = locality.getLongitude();
        }
        property.updateLocation(locality, request.addressLine(), city.name(),
                city.state(), request.pincode(), latitude, longitude);

        property.setDescriptionSimhash(com.nivas.moderation.checks.SimHash.of(request.description()));
        property.setAvailableFrom(request.availableFrom());
        property.setReraId(reraId(request.reraId()));
        property.updateAttributes(request.possessionStatus(), request.tenantPreference(), request.facing());
        projectRera.require(property.getListingType(), property.getPossessionStatus(), property.getState(),
                property.getReraId());
        if (request.addressVisibility() != null) {
            property.setAddressVisibility(request.addressVisibility());
        } else if (property.getId() == null) {
            // F-27: an owner's address stays private unless they choose otherwise;
            // an agent's office or project address is usually public.
            property.setAddressVisibility(principal.getRole() == Role.AGENT
                    ? com.nivas.contracts.listing.AddressVisibility.PUBLIC
                    : com.nivas.contracts.listing.AddressVisibility.PRIVATE);
        }
        // F-46 (BE1-22): left out means unchanged, and today's behaviour on a new listing.
        property.setContactSettings(
                request.contactPreference() != null ? request.contactPreference() : property.getContactPreference(),
                request.conquestOptOut() != null ? request.conquestOptOut() : property.isConquestOptOut());

        Set<Amenity> amenities = request.amenities() == null ? EnumSet.noneOf(Amenity.class) : request.amenities();
        property.replaceAmenities(amenities);

        if (request.images() != null) {
            // Position comes from list order in the aggregate, never the request, so
            // a client cannot create a positional collision.
            property.replaceImages(attachments.resolve(request.images(), property, principal));
        }
    }

    /** What the price outlier check compares a listing with; a change re-runs it. */
    private static List<Object> priceComparison(Property property) {
        return java.util.Arrays.asList(property.getPrice() == null ? null : property.getPrice().stripTrailingZeros(),
                property.getBedrooms(), property.getLocality() == null ? null : property.getLocality().getId(),
                property.getListingType(), property.getPropertyType());
    }

    private void checkPrice(Property property, PlaceDirectory.City city, UpsertPropertyRequest request) {
        publishChecks.checkPrice(property, city.slug(),
                property.getLocality() == null ? null : property.getLocality().getSlug(),
                request.confirmWarnings(), clock.instant());
    }

    /** Owners manage their own listings; admins manage anyone's. */
    private static void requireCanManage(Property property, AppUserPrincipal principal) {
        if (principal.getRole() == Role.ADMIN || property.isOwnedBy(principal.getId())) {
            return;
        }
        throw new ForbiddenException("You can only manage your own listings");
    }

    /**
     * A blank RERA id means none; anything else must pass the public RERA rule
     * (DEC-82/82a) and is stored as the website shows it, normalised.
     */
    static String reraId(String requested) {
        if (requested == null || requested.isBlank()) {
            return null;
        }
        String value = ReraIds.publicValue(requested);
        if (value == null) {
            throw new com.nivas.common.exception.InvalidParameterException("reraId is not a RERA registration number",
                    List.of(new ApiException.FieldError("reraId", "invalid_parameter", ReraIds.MESSAGE)));
        }
        return value;
    }
}
