package com.nivas.delivery;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.analytics.AnalyticsStatsClient;
import com.nivas.analytics.AnalyticsStatsClient.DayStats;
import com.nivas.analytics.AnalyticsStatsClient.PlacementStats;
import com.nivas.billing.OrderPlacements;
import com.nivas.billing.PaymentOrderRepository;
import com.nivas.billing.domain.PaymentOrder;
import com.nivas.common.exception.NotFoundException;
import com.nivas.contracts.identity.Role;
import com.nivas.delivery.DeliveryDtos.DayDelivery;
import com.nivas.delivery.DeliveryDtos.DeliveryReport;
import com.nivas.delivery.DeliveryDtos.PlacementDelivery;
import com.nivas.listingref.ListingRef;
import com.nivas.listingref.ListingRefRepository;
import com.nivas.placement.PlacementRepository;
import com.nivas.placement.PlacementService;
import com.nivas.placement.domain.Placement;
import com.nivas.placement.domain.Surface;
import com.nivas.security.AppUserPrincipal;

/**
 * What a promotion delivered (F-08, BE2-18): per placement and day,
 * impressions, clicks and leads from analytics, and the days its listing could
 * not be shown. Only the buyer or an admin may read an order's report; to
 * anyone else it does not exist (404). No seeker data is ever part of it.
 */
@Service
public class DeliveryService {

    private final PaymentOrderRepository orders;
    private final PlacementRepository placements;
    private final PlacementService placementService;
    private final ListingRefRepository listings;
    private final AnalyticsStatsClient analytics;
    private final JdbcClient jdbc;
    private final Clock clock;
    private final Map<String, String> surfaceNames = new ConcurrentHashMap<>();

    public DeliveryService(PaymentOrderRepository orders, PlacementRepository placements,
            PlacementService placementService, ListingRefRepository listings, AnalyticsStatsClient analytics,
            JdbcClient jdbc, Clock clock) {
        this.orders = orders;
        this.placements = placements;
        this.placementService = placementService;
        this.listings = listings;
        this.analytics = analytics;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** The order, if this caller may see it: its buyer, or an admin. */
    @Transactional(readOnly = true)
    public PaymentOrder visibleOrder(UUID orderId, AppUserPrincipal caller) {
        Optional<PaymentOrder> order = caller != null && caller.getRole() == Role.ADMIN
                ? orders.findById(orderId)
                : orders.findByIdAndUserId(orderId, caller == null ? null : caller.getId());
        return order.orElseThrow(() -> NotFoundException.of("Order", orderId));
    }

    @Transactional(readOnly = true)
    public DeliveryReport forOrder(UUID orderId, AppUserPrincipal caller) {
        PaymentOrder order = visibleOrder(orderId, caller);
        return report(order.getId(), placements.findByOrderId(order.getId()));
    }

    /** Every placement the caller bought, optionally for one listing (§3.14 {@code /placements/mine}). */
    @Transactional(readOnly = true)
    public List<PlacementDelivery> mine(UUID userId, UUID listingId) {
        List<UUID> ids = jdbc.sql("""
                SELECT p.id FROM placements p JOIN orders o ON o.id = p.order_id
                WHERE o.user_id = :user AND (CAST(:listing AS uuid) IS NULL OR p.property_id = :listing)
                  AND p.status <> 'CANCELLED'
                ORDER BY p.starts_on DESC, p.surface, p.slot_index
                """)
                .param("user", userId)
                .param("listing", listingId)
                .query(UUID.class)
                .list();
        return report(null, placements.findAllById(ids).stream()
                .sorted(Comparator.comparing(Placement::getStartsOn).reversed()
                        .thenComparing(p -> p.getSurface().name()).thenComparing(Placement::getSlotIndex))
                .toList()).placements();
    }

    private DeliveryReport report(UUID orderId, List<Placement> booked) {
        LocalDate today = placementService.today();
        Map<UUID, LocalDate> lastDay = new HashMap<>();
        LocalDate from = null;
        LocalDate to = null;
        for (Placement placement : booked) {
            LocalDate last = lastServedDay(placement, today);
            if (last.isBefore(placement.getStartsOn())) {
                continue;
            }
            lastDay.put(placement.getId(), last);
            from = from == null || placement.getStartsOn().isBefore(from) ? placement.getStartsOn() : from;
            to = to == null || last.isAfter(to) ? last : to;
        }
        Optional<List<PlacementStats>> stats = lastDay.isEmpty() ? Optional.of(List.of())
                : analytics.stats(lastDay.keySet(), from, to);
        Map<UUID, List<DayStats>> byPlacement = new HashMap<>();
        stats.ifPresent(list -> list.forEach(s -> byPlacement.put(s.placementId(), s.days())));

        Map<UUID, Optional<ListingRef>> listingCache = new HashMap<>();
        List<PlacementDelivery> out = new ArrayList<>(booked.size());
        for (Placement placement : booked.stream()
                .sorted(Comparator.comparing((Placement p) -> p.getSurface().name())
                        .thenComparing(Placement::getSlotIndex))
                .toList()) {
            Optional<ListingRef> listing = listingCache.computeIfAbsent(placement.getPropertyId(),
                    listings::findById);
            out.add(delivery(placement, listing, today, lastDay.get(placement.getId()),
                    stats.isPresent() ? byPlacement.getOrDefault(placement.getId(), List.of()) : null));
        }
        if (orderId == null) {
            // /placements/mine keeps the caller's order (newest first).
            Map<UUID, PlacementDelivery> byId = new HashMap<>();
            out.forEach(d -> byId.put(d.placementId(), d));
            out = booked.stream().map(p -> byId.get(p.getId())).toList();
        }
        return new DeliveryReport(orderId, clock.instant(), stats.isPresent(), out);
    }

    private PlacementDelivery delivery(Placement placement, Optional<ListingRef> listing, LocalDate today,
            LocalDate last, List<DayStats> stats) {
        List<DayDelivery> days = null;
        List<LocalDate> ineligible = null;
        Long impressions = null;
        Long clicks = null;
        Long leads = null;
        if (stats != null) {
            days = new ArrayList<>();
            ineligible = new ArrayList<>();
            long i = 0;
            long c = 0;
            long l = 0;
            if (last != null) {
                for (DayStats day : stats) {
                    if (day.day().isBefore(placement.getStartsOn()) || day.day().isAfter(last)) {
                        continue;
                    }
                    days.add(new DayDelivery(day.day(), day.impressions(), day.clicks(), day.leads(),
                            day.eligible()));
                    if (!day.eligible()) {
                        ineligible.add(day.day());
                    }
                    i += day.impressions();
                    c += day.clicks();
                    l += day.leads();
                }
            }
            days.sort(Comparator.comparing(DayDelivery::day));
            impressions = i;
            clicks = c;
            leads = l;
        }
        BigDecimal ctr = impressions == null || impressions == 0 ? null
                : BigDecimal.valueOf(clicks * 100).divide(BigDecimal.valueOf(impressions), 1, RoundingMode.HALF_UP);
        Long sends = placement.getSurface() == Surface.ALERT_EMAIL ? impressions : null;
        return new PlacementDelivery(placement.getId(), placement.getOrderId(), placement.getPropertyId(),
                placement.getSurface().name(), surfaceName(placement.getSurface()), placement.getScopeKey(),
                OrderPlacements.scopeName(placement, listing), placement.getStartsOn(), placement.getEndsOn(),
                OrderPlacements.status(placement, today), placement.getReleasedOn(), impressions, clicks, ctr, leads,
                sends, days, ineligible);
    }

    /** The last day a placement ran or runs: today, the day before its release or move, or its last booked day. */
    static LocalDate lastServedDay(Placement placement, LocalDate today) {
        LocalDate last = placement.getEndsOn().minusDays(1);
        if (today.isBefore(last)) {
            last = today;
        }
        LocalDate endedEarly = placement.endedEarlyOn();
        if (endedEarly != null && endedEarly.minusDays(1).isBefore(last)) {
            last = endedEarly.minusDays(1);
        }
        return last;
    }

    private String surfaceName(Surface surface) {
        return surfaceNames.computeIfAbsent(surface.name(), code -> jdbc
                .sql("SELECT name FROM placement_surfaces WHERE code = :code")
                .param("code", code)
                .query(String.class)
                .optional()
                .orElse(code));
    }
}
