package com.nivas.billing;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.billing.domain.PackageType;
import com.nivas.billing.domain.PaymentOrder;
import com.nivas.billing.domain.SalesPackage;
import com.nivas.billing.domain.Subscription;
import com.nivas.billing.domain.SubscriptionStatus;
import com.nivas.common.exception.BadRequestException;
import com.nivas.common.exception.ConflictException;
import com.nivas.common.exception.NotFoundException;
import com.nivas.contracts.events.EntitlementChanged;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.listingref.ListingRefRepository;
import com.nivas.messaging.OutboxRecorder;
import com.nivas.placement.PlacementService;

/**
 * Entitlements: what a user is allowed to do, and what they have bought.
 *
 * <p>Kept separate from {@link OrderService}, which deals with money changing
 * hands. This class only answers questions like "may this listing go live".
 *
 * <p>Since the split, the publish gate itself lives in listing-service, which
 * decides from a replica fed by {@code billing.entitlement-changed}. So every
 * change to what a user may do — a plan granted, renewed, expired or cancelled —
 * records that event in the same transaction as the change. Miss one and
 * listing-service enforces a limit the seller no longer has.
 */
@Service
public class BillingService {

    private static final Logger log = LoggerFactory.getLogger(BillingService.class);

    /** Everyone gets this the first time they need a subscription. */
    public static final String FREE_PACKAGE_CODE = "FREE_LISTING";

    /** Placement periods are calendar dates in India, whatever the server's zone. */
    static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");

    private final SalesPackageRepository packageRepository;
    private final SubscriptionRepository subscriptionRepository;
    private final ListingRefRepository listings;
    private final PlacementService placementService;
    private final OutboxRecorder outbox;
    private final EntitlementVersions versions;
    private final Clock clock;

    public BillingService(SalesPackageRepository packageRepository,
            SubscriptionRepository subscriptionRepository,
            ListingRefRepository listings,
            PlacementService placementService,
            OutboxRecorder outbox,
            EntitlementVersions versions,
            Clock clock) {
        this.packageRepository = packageRepository;
        this.subscriptionRepository = subscriptionRepository;
        this.listings = listings;
        this.placementService = placementService;
        this.outbox = outbox;
        this.versions = versions;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public List<SalesPackage> catalogue() {
        return packageRepository.findByActiveTrueOrderBySortOrderAsc();
    }

    @Transactional(readOnly = true)
    public SalesPackage requirePackage(String code) {
        return packageRepository.findByCodeAndActiveTrue(code)
                .orElseThrow(() -> NotFoundException.of("Package", code));
    }

    /**
     * The user's current plan, creating a free one if they have none.
     *
     * <p>Everyone is on a plan, always — that is what makes the quota check
     * unconditional rather than a special case for people who have never paid.
     */
    @Transactional
    public Subscription currentSubscription(UUID userId) {
        Instant now = clock.instant();
        Optional<Subscription> active =
                subscriptionRepository.findByUserIdAndStatus(userId, SubscriptionStatus.ACTIVE);

        if (active.isPresent() && active.get().isActiveAt(now)) {
            return active.get();
        }

        // Lapsed. Retire it so the partial unique index lets a new one in, and
        // tell listing-service — the expiry job may simply not have run yet.
        active.ifPresent(subscription -> {
            subscription.expire();
            subscriptionRepository.saveAndFlush(subscription);
            log.info("Subscription {} expired for user {}", subscription.getId(), userId);
            publishFreeTier(userId);
        });

        // Concurrent first reads would otherwise race on the one-active index.
        SalesPackage free = requirePackage(FREE_PACKAGE_CODE);
        subscriptionRepository.insertActiveIfAbsent(userId, free.getId(), now, now.plus(free.duration()));
        return subscriptionRepository.findByUserIdAndStatus(userId, SubscriptionStatus.ACTIVE)
                .orElseThrow(() -> new IllegalStateException("No active subscription for " + userId));
    }

    /**
     * What the user may do right now, as the latest {@code entitlement-changed}
     * event says it or will once it is delivered. Changes nothing: a lapsed plan
     * reads as the free tier here and is retired by the expiry job.
     */
    @Transactional(readOnly = true)
    public EntitlementChanged currentEntitlement(UUID userId) {
        Instant now = clock.instant();
        return subscriptionRepository.findByUserIdAndStatus(userId, SubscriptionStatus.ACTIVE)
                .filter(subscription -> subscription.isActiveAt(now))
                .map(BillingService::entitlement)
                .orElseGet(() -> freeTier(userId));
    }

    /**
     * How many more listings this user may publish.
     *
     * <p>Counts what is live rather than what was ever created: archiving a
     * listing should genuinely free a slot, otherwise the free tier becomes
     * "one listing, ever" rather than "one at a time". "Live" comes from the
     * listing replica, so it can trail listing-service by a moment; the
     * authoritative gate is listing-service's own count.
     */
    @Transactional
    public Quota listingQuota(UUID userId) {
        Subscription subscription = currentSubscription(userId);
        int allowed = subscription.listingQuota();
        long used = listings.countByOwnerIdAndStatus(userId, PropertyStatus.ACTIVE);

        return new Quota(subscription.getSalesPackage().getCode(), allowed, used,
                Math.max(0, allowed - used));
    }

    /**
     * Refuses, before any money is taken, a listing pack that would replace a
     * running paid plan with one too small for what the seller has live.
     *
     * <p>A different pack replaces the current plan when it is paid for (see
     * {@link #grantSubscription}), so a 5-pack bought on a 25-pack with twenty
     * live listings used to leave the seller fifteen over quota (API-9, PM-8).
     * Renewing the same pack, or switching to one that fits, is unaffected.
     *
     * @throws ConflictException naming the live count and the new limit
     */
    @Transactional(readOnly = true)
    public void requireFitsCurrentListings(UUID userId, SalesPackage target) {
        if (target.getPackageType() != PackageType.LISTING || target.getListingQuota() == null) {
            return;
        }
        Instant now = clock.instant();
        Optional<Subscription> current = subscriptionRepository.findByUserIdAndStatus(userId,
                SubscriptionStatus.ACTIVE).filter(s -> s.isActiveAt(now));
        if (current.isEmpty() || current.get().getSalesPackage().isFree()
                || current.get().getSalesPackage().getId().equals(target.getId())) {
            return;
        }
        long live = listings.countByOwnerIdAndStatus(userId, PropertyStatus.ACTIVE);
        int allowed = target.getListingQuota();
        if (live > allowed) {
            throw new ConflictException(
                    "You have %d live listings; this pack allows %d. Archive some first or choose a bigger pack."
                            .formatted(live, allowed));
        }
    }

    /**
     * Applies a paid order's entitlements.
     *
     * <p>Called only from the webhook path, only once per order — see
     * {@link OrderService}. Splitting by package type here keeps the payment
     * code free of any knowledge about listings or slots.
     *
     * @return false when a placement's inventory was sold while the buyer was
     *         paying, so nothing was delivered and the money is owed back.
     *         Listing quota is never scarce, so a plan always returns true.
     */
    @Transactional
    public boolean fulfil(PaymentOrder order) {
        SalesPackage salesPackage = order.getSalesPackage();

        if (salesPackage.getPackageType() == PackageType.LISTING) {
            grantSubscription(order, salesPackage);
            return true;
        }

        if (order.getPropertyId() == null) {
            throw new BadRequestException("A placement order must name the listing it promotes");
        }

        LocalDate from = LocalDate.ofInstant(clock.instant(), INDIA);
        LocalDate to = from.plusDays(salesPackage.getDurationDays());
        // A placement carries no listing quota (and, since the launch
        // catalogue, no package carries auto-verify): the user's plan is
        // unchanged, so there is no entitlement to publish.
        return placementService.tryBook(salesPackage, order.getPropertyId(), order.getId(),
                order.getCity(), from, to).isPresent();
    }

    private void grantSubscription(PaymentOrder order, SalesPackage salesPackage) {
        UUID userId = order.getUserId();
        Instant now = clock.instant();
        Optional<Subscription> existing =
                subscriptionRepository.findByUserIdAndStatus(userId, SubscriptionStatus.ACTIVE);

        // Same plan, still running: a renewal extends it rather than replacing it.
        if (existing.isPresent() && existing.get().isActiveAt(now)
                && existing.get().getSalesPackage().getId().equals(salesPackage.getId())) {
            Subscription renewed = existing.get();
            renewed.renew(order.getId(), now);
            subscriptionRepository.save(renewed);
            log.info("Renewed {} for user {} until {}", salesPackage.getCode(), userId, renewed.getExpiresAt());
            publish(renewed);
            return;
        }

        /*
         * Retire whatever they were on, and flush before inserting.
         *
         * saveAndFlush, not save. Hibernate's action queue executes inserts
         * before updates within a flush, so a plain save() leaves the new
         * ACTIVE row being inserted while the old one is still ACTIVE — and
         * uq_subscriptions_one_active rejects it. The upgrade then fails with a
         * constraint violation on the very index that exists to protect this
         * invariant.
         *
         * Observed, not theoretical: buying a listing pack failed here every
         * time until the flush was added.
         */
        existing.ifPresent(previous -> {
            previous.expire();
            subscriptionRepository.saveAndFlush(previous);
        });

        Subscription granted = subscriptionRepository.save(
                new Subscription(userId, salesPackage, order.getId(), now));

        log.info("Granted {} to user {} until {}", salesPackage.getCode(), userId, granted.getExpiresAt());
        publish(granted);
    }

    /**
     * Expires one lapsed subscription, re-checking under the row's optimistic
     * lock so a renewal that landed between the scan and here wins.
     *
     * @return true when this call expired it
     */
    @Transactional
    public boolean expireIfLapsed(UUID subscriptionId) {
        Subscription subscription = subscriptionRepository.findById(subscriptionId).orElse(null);
        if (subscription == null || subscription.getStatus() != SubscriptionStatus.ACTIVE
                || subscription.isActiveAt(clock.instant())) {
            return false;
        }
        subscription.expire();
        subscriptionRepository.save(subscription);
        log.info("Subscription {} ({}) expired for user {}", subscription.getId(),
                subscription.getSalesPackage().getCode(), subscription.getUserId());
        publishFreeTier(subscription.getUserId());
        return true;
    }

    /** Ids of ACTIVE subscriptions past their expiry, oldest first. */
    @Transactional(readOnly = true)
    public List<UUID> lapsedSubscriptionIds(int limit) {
        return subscriptionRepository.findLapsedIds(clock.instant(), PageRequest.of(0, limit));
    }

    /**
     * Cancels a user's paid plan now — a refund or an abuse case. The user drops
     * to the free tier immediately, and listing-service hears about it.
     */
    @Transactional
    public Subscription cancel(UUID subscriptionId) {
        Subscription subscription = subscriptionRepository.findById(subscriptionId)
                .orElseThrow(() -> NotFoundException.of("Subscription", subscriptionId));
        if (subscription.getStatus() != SubscriptionStatus.ACTIVE) {
            throw new BadRequestException("Only an active subscription can be cancelled");
        }
        subscription.cancel();
        subscriptionRepository.save(subscription);
        log.info("Subscription {} cancelled for user {}", subscription.getId(), subscription.getUserId());
        publishFreeTier(subscription.getUserId());
        return subscription;
    }

    private void publish(Subscription subscription) {
        record(entitlement(subscription));
    }

    private static EntitlementChanged entitlement(Subscription subscription) {
        SalesPackage salesPackage = subscription.getSalesPackage();
        return new EntitlementChanged(subscription.getUserId(), salesPackage.getCode(),
                subscription.listingQuota(), salesPackage.isAutoVerify(), subscription.getExpiresAt());
    }

    /**
     * After a paid plan ends the user is on the free tier. Sent as the
     * resulting totals, never a delta, so a consumer that missed an event is
     * corrected by the next one. validUntil is null: the free tier does not
     * lapse in any way a consumer needs to act on.
     */
    private void publishFreeTier(UUID userId) {
        record(freeTier(userId));
    }

    private EntitlementChanged freeTier(UUID userId) {
        SalesPackage free = requirePackage(FREE_PACKAGE_CODE);
        Integer quota = free.getListingQuota();
        return new EntitlementChanged(userId, free.getCode(), quota == null ? 0 : quota, free.isAutoVerify(), null);
    }

    private void record(EntitlementChanged change) {
        // Keyed by user: every entitlement event for one seller lands on one
        // partition. The version lets a consumer ignore an older one even if
        // it arrives later (a replay, or a relay that published out of order).
        outbox.record(Topics.BILLING, EventTypes.ENTITLEMENT_CHANGED, change.userId().toString(),
                versions.next(change.userId()), change);
    }

    public record Quota(String packageCode, int allowed, long used, long remaining) {

        public boolean isFull() {
            return remaining <= 0;
        }
    }
}
