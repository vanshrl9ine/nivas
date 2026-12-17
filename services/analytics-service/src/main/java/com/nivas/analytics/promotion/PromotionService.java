package com.nivas.analytics.promotion;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.analytics.AnalyticsProperties;
import com.nivas.analytics.promotion.PromotionDtos.ClickRequest;
import com.nivas.analytics.promotion.PromotionDtos.ClickResponse;
import com.nivas.analytics.promotion.PromotionDtos.DayStats;
import com.nivas.analytics.promotion.PromotionDtos.EventItem;
import com.nivas.analytics.promotion.PromotionDtos.EventsRequest;
import com.nivas.analytics.promotion.PromotionDtos.PlacementStats;
import com.nivas.analytics.promotion.PromotionStore.Counter;
import com.nivas.analytics.promotion.PromotionStore.DayRow;
import com.nivas.analytics.promotion.PromotionStore.ListingState;
import com.nivas.analytics.promotion.PromotionStore.RecordedClick;
import com.nivas.analytics.promotion.PromotionTokenReader.PromoClaims;
import com.nivas.common.BotUserAgents;
import com.nivas.contracts.events.LeadEvent;
import com.nivas.contracts.events.PromotionEvent;

/**
 * Counting promoted impressions, clicks and leads (BE2-16; §3.11, §A4.8).
 *
 * <p>What is dropped is dropped silently (bots, the seller looking at their own
 * card, an IP over its allowance, a click on a listing that has gone), so the
 * reasons do not leak. What is counted is counted once: a page view counts a
 * card once, a link counts one click per 10 minutes, an email redelivery and
 * a lead event replay count nothing more. A lead counts for a placement when
 * it carries a token that was clicked no more than 24 hours earlier (DEC-31).
 */
@Service
public class PromotionService {

    private static final Logger log = LoggerFactory.getLogger(PromotionService.class);

    static final Pattern PAGE_VIEW_ID =
            Pattern.compile("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$");
    static final int MAX_EVENTS = 10;
    static final Set<String> TYPES = Set.of("IMPRESSION", "CLICK");
    static final int MAX_STATS_IDS = 200;
    static final int MAX_STATS_DAYS = 400;
    /** Lead-service and analytics clocks are not the same clock. */
    private static final Duration CLOCK_SKEW = Duration.ofMinutes(5);
    /** Kafka may redeliver long after a page view would have been forgotten. */
    private static final Duration EVENT_KEY_RETENTION = Duration.ofDays(31);

    private final PromotionStore store;
    private final PromotionTokenReader tokens;
    private final IpEventLimiter limiter;
    private final BotUserAgents bots;
    private final PromotionProperties properties;
    private final AnalyticsProperties analytics;
    private final Clock clock;

    public PromotionService(PromotionStore store, PromotionTokenReader tokens, IpEventLimiter limiter,
            BotUserAgents bots, PromotionProperties properties, AnalyticsProperties analytics, Clock clock) {
        this.store = store;
        this.tokens = tokens;
        this.limiter = limiter;
        this.bots = bots;
        this.properties = properties;
        this.analytics = analytics;
        this.clock = clock;
    }

    // -- POST /api/v1/analytics/promotion-events ------------------------------------

    /**
     * The beacon. Malformed batches are refused before any token is read, and a
     * single bad token refuses the whole batch, so nothing in it is counted.
     */
    @Transactional
    public void intake(EventsRequest body, String userAgent, UUID viewerId, String ip) {
        if (body == null || body.pageViewId() == null || !PAGE_VIEW_ID.matcher(body.pageViewId()).matches()) {
            throw PromotionApiException.invalidParameter("pageViewId must be a random UUID (version 4)");
        }
        List<EventItem> events = body.events();
        if (events == null || events.isEmpty()) {
            throw PromotionApiException.invalidParameter("A batch needs at least one event");
        }
        if (events.size() > MAX_EVENTS) {
            throw PromotionApiException.invalidParameter("At most " + MAX_EVENTS + " events");
        }
        for (EventItem event : events) {
            if (event == null || event.type() == null || !TYPES.contains(event.type())) {
                throw PromotionApiException.invalidParameter("type is IMPRESSION or CLICK");
            }
        }
        List<PromoClaims> claims = new ArrayList<>(events.size());
        for (EventItem event : events) {
            claims.add(tokens.read(event.token())
                    .orElseThrow(() -> PromotionApiException.invalidToken("A token is not valid")));
        }

        if (bots.isBot(userAgent)) {
            return;
        }
        int allowed = limiter.allow(ip, events.size());
        UUID pageView = UUID.fromString(body.pageViewId());
        Instant now = clock.instant();
        LocalDate day = dayOf(now);
        Map<UUID, Optional<ListingState>> listings = new HashMap<>();

        for (int i = 0; i < allowed; i++) {
            PromoClaims claim = claims.get(i);
            String type = events.get(i).type();
            Optional<ListingState> listing = listings.computeIfAbsent(claim.listingId(), store::listing);
            if (viewerId != null && listing.map(ListingState::ownerId).filter(viewerId::equals).isPresent()) {
                continue; // the seller looking at their own card
            }
            boolean click = "CLICK".equals(type);
            if (click && listing.isPresent() && !listing.get().active()) {
                continue; // T-02: a click on a listing that is no longer live
            }
            boolean first = store.markSeen(pageView, claim.placementId(), claim.position(), type, now);
            if (first) {
                store.add(claim.placementId(), day, claim.channel(), claim.listingId(),
                        click ? Counter.CLICKS : Counter.IMPRESSIONS);
            }
            if (click) {
                store.recordClick(PromotionTokenReader.hash(events.get(i).token()), claim.placementId(),
                        claim.listingId(), claim.channel(), now, first);
            }
        }
    }

    // -- POST /api/v1/analytics/promotion-clicks --------------------------------------

    /** An email or in-app link click, taken in by the website's {@code /r/[token]} route. */
    @Transactional
    public ClickResponse click(ClickRequest body, boolean fromEdge) {
        if (!fromEdge) {
            throw PromotionApiException.edgeOnly();
        }
        if (body == null) {
            throw PromotionApiException.invalidToken("This link is not valid");
        }
        PromoClaims claim = tokens.read(body.token())
                .orElseThrow(() -> PromotionApiException.invalidToken("This link is not valid"));

        Optional<ListingState> listing = store.listing(claim.listingId());
        boolean live = listing.map(ListingState::active).orElse(false);
        String citySlug = listing.map(ListingState::citySlug).orElse(null);

        String method = body.method() == null ? "GET" : body.method().trim().toUpperCase(Locale.ROOT);
        if (live && "GET".equals(method) && !bots.isBot(body.userAgent())) {
            String hash = PromotionTokenReader.hash(body.token());
            Instant now = clock.instant();
            store.lockToken(hash);
            boolean counted = !store.countedClickSince(hash, now.minus(properties.clickWindow()));
            store.recordClick(hash, claim.placementId(), claim.listingId(), claim.channel(), now, counted);
            if (counted) {
                store.add(claim.placementId(), dayOf(now), claim.channel(), claim.listingId(), Counter.CLICKS);
            }
        }
        return live
                ? ClickResponse.live(listing.get().ref(), listing.get().slug(), citySlug)
                : ClickResponse.gone(citySlug);
    }

    // -- events --------------------------------------------------------------------------

    /** A {@code PromotionEvent} (EMAIL impressions from notification-service), counted once per dedupeKey. */
    @Transactional
    public boolean recordEvent(PromotionEvent event) {
        String key = event.effectiveDedupeKey();
        if (key == null || event.placementId() == null || event.listingId() == null || event.type() == null
                || event.channel() == null) {
            log.warn("Dropped a promotion event without its ids, type or channel");
            return false;
        }
        if (!store.markEventKey(key)) {
            return false;
        }
        Instant at = event.occurredAt() != null ? event.occurredAt() : clock.instant();
        store.add(event.placementId(), dayOf(at), event.channel().name(), event.listingId(),
                event.type() == PromotionEvent.Type.CLICK ? Counter.CLICKS : Counter.IMPRESSIONS);
        return true;
    }

    /**
     * Credits a lead to the placement whose card was clicked, when the lead
     * carries that card's token, is for the same listing and arrives within 24
     * hours of the recorded click (DEC-31). The token itself may have expired
     * by then (a WEB token lives 24 hours from issue); the click was checked
     * when it was taken in.
     */
    @Transactional
    public boolean attributeLead(LeadEvent lead, Instant leadAt) {
        String token = lead.promotionToken();
        if (token == null || token.isBlank() || lead.leadId() == null || lead.listingId() == null) {
            return false;
        }
        Optional<RecordedClick> click = store.latestClick(PromotionTokenReader.hash(token),
                leadAt.minus(properties.attributionWindow()), leadAt.plus(CLOCK_SKEW));
        if (click.isEmpty() || !click.get().listingId().equals(lead.listingId())) {
            return false;
        }
        LocalDate day = dayOf(leadAt);
        if (!store.markLead(lead.leadId(), click.get().placementId(), day)) {
            return false;
        }
        store.add(click.get().placementId(), day, click.get().channel(), lead.listingId(), Counter.LEADS);
        return true;
    }

    // -- GET /internal/analytics/placements/stats ----------------------------------------

    @Transactional(readOnly = true)
    public List<PlacementStats> stats(String idsParam, String fromParam, String toParam) {
        List<UUID> ids = parseIds(idsParam);
        LocalDate from = parseDay(fromParam, "from");
        LocalDate to = parseDay(toParam, "to");
        if (to.isBefore(from)) {
            throw PromotionApiException.invalidParameter("from is after to");
        }
        if (from.plusDays(MAX_STATS_DAYS).isBefore(to)) {
            throw PromotionApiException.invalidParameter("At most " + MAX_STATS_DAYS + " days at a time");
        }

        Map<UUID, Map<LocalDate, DayRow>> rows = new HashMap<>();
        for (DayRow row : store.days(ids, from, to)) {
            rows.computeIfAbsent(row.placementId(), id -> new HashMap<>()).put(row.day(), row);
        }
        List<PlacementStats> out = new ArrayList<>(ids.size());
        for (UUID id : ids) {
            Set<LocalDate> ineligible = store.listingOf(id)
                    .map(listing -> (Set<LocalDate>) new HashSet<>(store.ineligibleDays(listing, from, to)))
                    .orElse(Set.of());
            Map<LocalDate, DayRow> byDay = rows.getOrDefault(id, Map.of());
            List<DayStats> days = new ArrayList<>();
            for (LocalDate day = from; !day.isAfter(to); day = day.plusDays(1)) {
                DayRow row = byDay.get(day);
                days.add(new DayStats(day, row == null ? 0 : row.impressions(), row == null ? 0 : row.clicks(),
                        row == null ? 0 : row.leads(), !ineligible.contains(day)));
            }
            out.add(new PlacementStats(id, List.copyOf(days)));
        }
        return out;
    }

    // -- housekeeping ----------------------------------------------------------------------

    @Transactional
    public int purge() {
        Instant now = clock.instant();
        return store.purge(now.minus(properties.retention())) + store.purgeEventKeys(now.minus(EVENT_KEY_RETENTION));
    }

    private LocalDate dayOf(Instant instant) {
        return instant.atZone(analytics.zone()).toLocalDate();
    }

    private static List<UUID> parseIds(String value) {
        if (value == null || value.isBlank()) {
            throw PromotionApiException.invalidParameter("ids is required");
        }
        Set<UUID> ids = new LinkedHashSet<>();
        for (String part : value.split(",")) {
            if (part.isBlank()) {
                continue;
            }
            try {
                ids.add(UUID.fromString(part.trim()));
            } catch (IllegalArgumentException ex) {
                throw PromotionApiException.invalidParameter("ids holds something that is not a placement id");
            }
        }
        if (ids.isEmpty() || ids.size() > MAX_STATS_IDS) {
            throw PromotionApiException.invalidParameter("ids holds 1 to " + MAX_STATS_IDS + " placement ids");
        }
        return List.copyOf(ids);
    }

    private static LocalDate parseDay(String value, String name) {
        if (value == null || value.isBlank()) {
            throw PromotionApiException.invalidParameter(name + " is required");
        }
        try {
            return LocalDate.parse(value.trim());
        } catch (DateTimeParseException ex) {
            throw PromotionApiException.invalidParameter(name + " is a date like 2026-12-16");
        }
    }
}
