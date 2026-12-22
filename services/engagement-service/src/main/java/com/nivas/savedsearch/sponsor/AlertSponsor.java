package com.nivas.savedsearch.sponsor;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.nivas.listingref.ListingRef;
import com.nivas.listingref.ListingRefRepository;
import com.nivas.savedsearch.ListingHeadline;
import com.nivas.savedsearch.domain.SavedSearch;
import com.nivas.searchclient.PromotedDtos.PromotedItem;
import com.nivas.searchclient.PromotedDtos.PromotedListing;
import com.nivas.searchclient.PromotedDtos.PromotedRequest;
import com.nivas.searchclient.SearchClient;
import com.nivas.searchclient.SearchDtos.SearchRequest;

/**
 * The F-07 sponsored home of an alert (ALERT_EMAIL): one per alert, after the
 * matched homes, never one of them, never the recipient's own, and the same
 * listing at most once per seeker per 24 hours.
 *
 * <p>Fails open everywhere: search down, no live placement, a malformed answer
 * or a capped listing all mean the alert goes without a sponsor.
 */
@Component
public class AlertSponsor {

    private static final Logger log = LoggerFactory.getLogger(AlertSponsor.class);

    static final String SURFACE = "ALERT_EMAIL";
    static final Duration CAP = Duration.ofHours(24);
    static final Duration KEEP = Duration.ofHours(48);

    /** What the alert shows and tracks for the sponsored home. */
    /** {@code title} is the generated {@link ListingHeadline}, never the seller's title (review B3-W2-2). */
    public record Sponsor(UUID placementId, UUID listingId, String ref, String slug, String title,
            String listingType, BigDecimal price, Short bedrooms, String localityName, String city,
            String coverImageUrl, String creativeSlot, String emailToken, String inAppToken) {
    }

    private final SearchClient search;
    private final ListingRefRepository listings;
    private final JdbcClient jdbc;
    private final Clock clock;

    public AlertSponsor(SearchClient search, ListingRefRepository listings, JdbcClient jdbc, Clock clock) {
        this.search = search;
        this.listings = listings;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /**
     * Asks search for the sponsor. Call outside the alert's transaction where
     * possible: it is an HTTP call.
     */
    public Optional<Sponsor> find(SavedSearch saved, SearchRequest criteria, Collection<UUID> matched) {
        if (criteria == null) {
            return Optional.empty();
        }
        try {
            Optional<Sponsor> sponsor = search.tryPromoted(new PromotedRequest(List.of(SURFACE), criteria,
                    List.copyOf(matched), saved.getUserId()))
                    .map(response -> response.alert() == null ? List.<PromotedItem>of() : response.alert())
                    .flatMap(items -> items.stream().findFirst())
                    .flatMap(AlertSponsor::toSponsor)
                    .filter(s -> !matched.contains(s.listingId()))
                    .map(this::withRef);
            if (sponsor.isPresent() && shownWithinCap(saved.getUserId(), sponsor.get().listingId())) {
                return Optional.empty();
            }
            return sponsor;
        } catch (RuntimeException ex) {
            log.debug("No sponsor for saved search {}: {}", saved.getId(), ex.toString());
            return Optional.empty();
        }
    }

    /** Records that the seeker was shown it; inside the alert's transaction, so a rolled-back alert counts nothing. */
    public void recordExposure(UUID userId, Sponsor sponsor) {
        jdbc.sql("""
                INSERT INTO alert_sponsor_exposures (user_id, listing_id, exposed_at)
                SELECT :u, :l, CAST(:at AS timestamptz) WHERE NOT EXISTS (SELECT 1 FROM deleted_users WHERE user_id = :u)""")
                .param("u", userId).param("l", sponsor.listingId())
                .param("at", java.sql.Timestamp.from(clock.instant()))
                .update();
    }

    boolean shownWithinCap(UUID userId, UUID listingId) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM alert_sponsor_exposures
                               WHERE user_id = :u AND listing_id = :l AND exposed_at > :since)""")
                .param("u", userId).param("l", listingId)
                .param("since", java.sql.Timestamp.from(clock.instant().minus(CAP)))
                .query(Boolean.class).single();
    }

    @Scheduled(fixedDelayString = "PT1H", initialDelayString = "PT10M")
    public void purge() {
        int removed = jdbc.sql("DELETE FROM alert_sponsor_exposures WHERE exposed_at < :before")
                .param("before", java.sql.Timestamp.from(clock.instant().minus(KEEP)))
                .update();
        if (removed > 0) {
            log.debug("Purged {} alert sponsor exposure(s)", removed);
        }
    }

    /** The §3.10 listing is a PropertySummary, which may not carry the ref yet: the replica has it. */
    private Sponsor withRef(Sponsor s) {
        if (s.ref() != null && !s.ref().isBlank()) {
            return s;
        }
        String ref = listings.findById(s.listingId()).map(ListingRef::getRef).orElse(null);
        return new Sponsor(s.placementId(), s.listingId(), ref, s.slug(), s.title(), s.listingType(), s.price(),
                s.bedrooms(), s.localityName(), s.city(), s.coverImageUrl(), s.creativeSlot(), s.emailToken(),
                s.inAppToken());
    }

    public static Optional<Sponsor> toSponsor(PromotedItem item) {
        PromotedListing l = item.listing();
        if (l == null || item.placementId() == null || l.id() == null || blank(item.emailToken())
                || blank(item.inAppToken())) {
            return Optional.empty();
        }
        try {
            return Optional.of(new Sponsor(UUID.fromString(item.placementId()), UUID.fromString(l.id()), l.ref(),
                    l.slug(), ListingHeadline.of(l.propertyType(), l.bedrooms(), l.listingType(), l.localityName(),
                            l.city()),
                    l.listingType(), l.price(), l.bedrooms(), l.localityName(), l.city(),
                    l.coverImageUrl(), item.creativeSlot(), item.emailToken(), item.inAppToken()));
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
