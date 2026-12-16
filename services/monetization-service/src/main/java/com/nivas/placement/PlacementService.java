package com.nivas.placement;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.billing.domain.SalesPackage;
import com.nivas.common.exception.ConflictException;
import com.nivas.listingref.ListingRef;
import com.nivas.listingref.ListingRefRepository;
import com.nivas.placement.domain.Placement;
import com.nivas.placement.domain.PlacementStatus;
import com.nivas.placement.domain.Surface;

/**
 * Books and reads placement inventory.
 *
 * <p>The whole model rests on one idea: an audience maximizer is not a special
 * kind of booking, it is a booking of <em>all</em> the slots on a surface. That
 * means exclusivity needs no code — once the slots are gone there is nothing
 * left to sell, and the exclusion constraint enforces it against concurrent
 * buyers for free.
 */
@Service
public class PlacementService {

    private static final Logger log = LoggerFactory.getLogger(PlacementService.class);

    /** Placement periods are calendar dates in India, whatever the server's zone. */
    private static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");

    private final PlacementRepository placementRepository;
    private final JdbcClient jdbcClient;
    private final ListingRefRepository listings;
    private final Clock clock;

    public PlacementService(PlacementRepository placementRepository, JdbcClient jdbcClient,
            ListingRefRepository listings, Clock clock) {
        this.placementRepository = placementRepository;
        this.jdbcClient = jdbcClient;
        this.listings = listings;
        this.clock = clock;
    }

    /** Today as placements count it. */
    public LocalDate today() {
        return LocalDate.ofInstant(clock.instant(), INDIA);
    }

    /**
     * Which slots are free on a surface for a period.
     *
     * <p>Advisory only. It exists so a buyer is told "sold out" before paying
     * rather than after, but it is not the guarantee — between this call and the
     * booking, somebody else may take the last slot. The database settles that.
     */
    @Transactional(readOnly = true)
    public Availability availability(Surface surface, String scope, LocalDate from, LocalDate to) {
        String scopeKey = surface.scopeKey(scope);
        int capacity = capacityOf(surface);

        Set<Short> taken = Set.copyOf(
                placementRepository.takenSlots(surface.name(), scopeKey, from, to));

        List<Short> free = new ArrayList<>();
        for (short slot = 0; slot < capacity; slot++) {
            if (!taken.contains(slot)) {
                free.add(slot);
            }
        }
        return new Availability(surface, scopeKey, capacity, free);
    }

    /**
     * Books every slot a package entitles the buyer to.
     *
     * <p>All-or-nothing, and deliberately so: an audience maximizer that got the
     * hero but only four of six featured slots is not what was sold.
     *
     * @throws ConflictException when the inventory was taken, including by a
     *                           concurrent buyer between the availability check
     *                           and the insert
     */
    @Transactional
    public List<Placement> book(SalesPackage salesPackage, UUID propertyId, UUID orderId,
            String scope, LocalDate from, LocalDate to) {
        return tryBook(salesPackage, propertyId, orderId, scope, from, to)
                .orElseThrow(() -> new ConflictException(
                        "That slot was taken while you were checking out. Please pick another period."));
    }

    /**
     * Books every slot a package entitles the buyer to, or nothing.
     *
     * <p>Returns empty when the inventory is gone, instead of throwing. That is
     * not a style choice. This runs inside the payment webhook's transaction,
     * after the money has been taken, and a constraint violation in Postgres
     * aborts the whole transaction: nothing after it, including recording that
     * the buyer is owed a refund, could be written. So the insert asks Postgres
     * to skip a conflicting row ({@code ON CONFLICT DO NOTHING}, which honours
     * the exclusion constraint) and the caller is told plainly that the slot is
     * gone.
     *
     * <p>The exclusion constraint is still what decides. The availability read
     * only picks which slot numbers to try; two buyers who both read "free"
     * still cannot both get one.
     */
    @Transactional
    public java.util.Optional<List<Placement>> tryBook(SalesPackage salesPackage, UUID propertyId, UUID orderId,
            String scope, LocalDate from, LocalDate to) {

        List<UUID> booked = new ArrayList<>();

        for (Map.Entry<Surface, Short> entry : salesPackage.getSlotsPerSurface().entrySet()) {
            Surface surface = entry.getKey();
            int wanted = entry.getValue();
            String scopeKey = surface.scopeKey(scope);

            Availability availability = availability(surface, scope, from, to);
            if (availability.freeSlots().size() < wanted) {
                log.info("Order {} wants {} slot(s) on {}{} but only {} are free",
                        orderId, wanted, surface, scopeKey.isEmpty() ? "" : " in " + scopeKey,
                        availability.freeSlots().size());
                return giveBack(booked);
            }

            for (int i = 0; i < wanted; i++) {
                short slot = availability.freeSlots().get(i);
                var id = insert(propertyId, orderId, salesPackage.getId(), surface, scopeKey, slot, from, to);
                if (id.isEmpty()) {
                    log.info("Slot {} on {} was taken between reading and booking for order {}",
                            slot, surface, orderId);
                    return giveBack(booked);
                }
                booked.add(id.get());
            }
        }

        log.info("Booked {} slot(s) for listing {} on order {}", booked.size(), propertyId, orderId);
        return java.util.Optional.of(placementRepository.findAllById(booked));
    }

    /**
     * Undoes a partial booking. Deleted rather than cancelled: these rows were
     * never visible to anyone (same transaction) and were never sold.
     */
    private java.util.Optional<List<Placement>> giveBack(List<UUID> booked) {
        if (!booked.isEmpty()) {
            jdbcClient.sql("DELETE FROM placements WHERE id IN (:ids)").param("ids", booked).update();
        }
        return java.util.Optional.empty();
    }

    /**
     * Inserted through JdbcClient rather than the repository.
     *
     * <p>{@code period} is a generated column, so Hibernate must not try to
     * write it — and the returned id is needed immediately. A short explicit
     * insert is clearer here than fighting the mapping.
     *
     * <p>Only a conflict is skipped. Any other failure — a foreign key to an
     * order that does not exist, a not-null violation — is a bug in the caller
     * and still throws. Dressing those up as "somebody else got there first"
     * once sent the search for a bug in exactly the wrong direction.
     *
     * @return empty when the slot was already taken
     */
    private java.util.Optional<UUID> insert(UUID propertyId, UUID orderId, UUID packageId, Surface surface,
            String scopeKey, short slot, LocalDate from, LocalDate to) {
        return jdbcClient.sql("""
                INSERT INTO placements
                    (property_id, order_id, package_id, surface, scope_key, slot_index, starts_on, ends_on)
                VALUES (:propertyId, :orderId, :packageId, :surface, :scopeKey, :slot, :startsOn, :endsOn)
                ON CONFLICT DO NOTHING
                RETURNING id
                """)
                .param("propertyId", propertyId)
                .param("orderId", orderId)
                .param("packageId", packageId)
                .param("surface", surface.name())
                .param("scopeKey", scopeKey)
                .param("slot", slot)
                .param("startsOn", from)
                .param("endsOn", to)
                .query(UUID.class)
                .optional();
    }

    /** Everything live on a surface today, best position first. */
    @Transactional(readOnly = true)
    public List<Placement> live(Surface surface, String scope, LocalDate onDay) {
        return placementRepository.liveOn(surface.name(), surface.scopeKey(scope), onDay);
    }

    /** Listing ids currently holding a slot on a surface, in slot order. */
    @Transactional(readOnly = true)
    public List<UUID> livePropertyIds(Surface surface, String scope, LocalDate onDay) {
        return live(surface, scope, onDay).stream()
                .map(Placement::getPropertyId)
                .distinct()
                .toList();
    }

    /**
     * Listing ids that may actually be shown on a surface today, in slot order.
     *
     * <p>A placement outlives its listing's state: a seller can sell, archive
     * or let a boosted listing expire mid-booking. The slot stays sold (the
     * booking was paid for) but the listing is not served, so a dead card never
     * appears in the hero. A listing the replica has not heard of yet is kept —
     * the consumer (search) drops non-live listings itself, and dropping it here
     * would hide a freshly paid boost for no reason.
     */
    @Transactional(readOnly = true)
    public List<UUID> servableListingIds(Surface surface, String scope, LocalDate onDay) {
        return servable(surface, scope, onDay).stream()
                .map(Placement::getPropertyId)
                .distinct()
                .toList();
    }

    /**
     * The placements behind {@link #servableListingIds}, one per slot, in slot
     * order: what search needs to sign a token per placement (BE2-14, §3.10).
     * A listing holding several slots (an audience maximizer) appears once per
     * slot.
     */
    @Transactional(readOnly = true)
    public List<Placement> servable(Surface surface, String scope, LocalDate onDay) {
        List<Placement> live = live(surface, scope, onDay);
        if (live.isEmpty()) {
            return live;
        }
        List<UUID> ids = live.stream().map(Placement::getPropertyId).distinct().toList();
        Set<UUID> notLive = listings.findByIdIn(ids).stream()
                .filter(ref -> !ref.isActive())
                .map(ListingRef::getId)
                .collect(Collectors.toSet());
        return live.stream().filter(p -> !notLive.contains(p.getPropertyId())).toList();
    }

    /**
     * Whether a scope's home page is under an exclusive takeover.
     *
     * <p>True when one listing holds every slot on the hero. Nothing sets a
     * "takeover" flag — this is derived from the inventory, which is the point
     * of modelling it as slots.
     */
    @Transactional(readOnly = true)
    public boolean isTakenOver(String scope, LocalDate onDay) {
        List<Placement> hero = live(Surface.CITY_HOME_HERO, scope, onDay);
        return hero.size() >= capacityOf(Surface.CITY_HOME_HERO)
                && hero.stream().map(Placement::getPropertyId).distinct().count() == 1;
    }

    @Transactional
    public void cancelForOrder(UUID orderId) {
        List<Placement> placements = placementRepository.findByOrderId(orderId);
        placements.forEach(Placement::cancel);
        placementRepository.saveAll(placements);
        if (!placements.isEmpty()) {
            log.info("Released {} slot(s) held by order {}", placements.size(), orderId);
        }
    }

    @Transactional
    public int expireFinished() {
        return placementRepository.expireFinished(today());
    }

    @Transactional(readOnly = true)
    public List<Placement> activeFor(UUID propertyId) {
        return placementRepository.findByPropertyIdAndStatus(propertyId, PlacementStatus.ACTIVE);
    }

    /**
     * Capacity comes from the database, not from the enum.
     *
     * <p>Widening the featured rail from six slots to eight is a commercial
     * decision; it should not need a deploy.
     */
    @Transactional(readOnly = true)
    public int capacityOf(Surface surface) {
        return jdbcClient.sql("SELECT capacity FROM placement_surfaces WHERE code = :code")
                .param("code", surface.name())
                .query(Integer.class)
                .optional()
                .orElseThrow(() -> new IllegalStateException(
                        "Surface " + surface + " has no row in placement_surfaces"));
    }

    /** Capacity for every surface, for the pricing page. */
    @Transactional(readOnly = true)
    public Map<Surface, Integer> capacities() {
        Map<Surface, Integer> result = new LinkedHashMap<>();
        for (Surface surface : Surface.values()) {
            result.put(surface, capacityOf(surface));
        }
        return result;
    }

    public record Availability(Surface surface, String scope, int capacity, List<Short> freeSlots) {

        public boolean soldOut() {
            return freeSlots.isEmpty();
        }

        public int freeCount() {
            return freeSlots.size();
        }
    }

    /** Convenience for the pricing page: what a package would cost in inventory terms. */
    public Map<Surface, Availability> availabilityFor(SalesPackage salesPackage, String scope,
            LocalDate from, LocalDate to) {
        return salesPackage.getSlotsPerSurface().keySet().stream()
                .collect(Collectors.toMap(
                        surface -> surface,
                        surface -> availability(surface, scope, from, to),
                        (a, b) -> a,
                        LinkedHashMap::new));
    }
}
