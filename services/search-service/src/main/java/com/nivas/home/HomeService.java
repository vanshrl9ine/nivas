package com.nivas.home;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.elasticsearch.client.elc.NativeQueryBuilder;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.SearchHit;
import org.springframework.data.elasticsearch.core.SearchHits;
import org.springframework.stereotype.Service;

import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.home.dto.HomeDtos.CityRef;
import com.nivas.home.dto.HomeDtos.HomePage;
import com.nivas.home.dto.HomeDtos.HomeSection;
import com.nivas.places.PlacesClient;
import com.nivas.placement.PlacementClient;
import com.nivas.promoted.PromotedSurface;
import com.nivas.promoted.PromotionTokens;
import com.nivas.search.PropertyDiscoveryService;
import com.nivas.search.PropertyQueryBuilder;
import com.nivas.search.PropertySummaryMapper;
import com.nivas.search.document.PropertyDocument;
import com.nivas.search.dto.SearchDtos.PropertySummary;
import com.nivas.search.dto.SearchDtos.Promotion;
import com.nivas.web.SearchApiException;

import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;

/**
 * Builds the national and per-city home pages.
 *
 * <p>A home page is a list of sections, assembled from three sources: sold
 * placement inventory, live popularity, and plain recency. The interesting rule
 * is what happens when one advertiser has bought the whole city — the page
 * collapses to their takeover, which is precisely what they paid for.
 */
@Service
public class HomeService {

    private static final int RAIL_SIZE = 8;

    private final PlacementClient placements;
    private final PropertyDiscoveryService discoveryService;
    private final ElasticsearchOperations operations;
    private final PlacesClient places;
    private final PropertyQueryBuilder queryBuilder;
    private final PromotionTokens tokens;
    private final long trendingMinViews;
    private final int trendingMinListings;

    public HomeService(PlacementClient placements, PropertyDiscoveryService discoveryService,
            ElasticsearchOperations operations, PlacesClient places, PropertyQueryBuilder queryBuilder,
            PromotionTokens tokens,
            @Value("${nivas.search.trending.min-views:20}") long trendingMinViews,
            @Value("${nivas.search.trending.min-listings:4}") int trendingMinListings) {
        this.trendingMinViews = Math.max(1, trendingMinViews);
        this.trendingMinListings = Math.max(1, trendingMinListings);
        this.tokens = tokens;
        this.placements = placements;
        this.discoveryService = discoveryService;
        this.operations = operations;
        this.places = places;
        this.queryBuilder = queryBuilder;
    }

    /**
     * The all-India page.
     *
     * <p>No takeover concept here: the national hero is a rotating pool of three
     * slots rather than something one advertiser can own outright. That is a
     * deliberate commercial decision, expressed as capacity rather than as code.
     */
    public HomePage national() {
        List<HomeSection> sections = new ArrayList<>();

        List<PropertySummary> hero = promoted(PlacementClient.NATIONAL_HOME_HERO, "",
                placements.live(PlacementClient.NATIONAL_HOME_HERO, null));
        if (!hero.isEmpty()) {
            sections.add(new HomeSection("hero", "Featured across India", "PROMOTED", hero));
        }

        sections.add(trendingOrRecent(null, "Trending this week", "Recently listed"));

        return new HomePage(null, false, sections);
    }

    /**
     * A city's page.
     *
     * <p>When an audience maximizer holds the hero, the page becomes that one
     * listing plus a short "also in this city" rail. Nothing checks a takeover
     * flag — monetization-service derives it from whether a
     * single listing holds every hero slot, which is the whole point of
     * modelling promotion as inventory.
     */
    public HomePage forCity(String city) {
        PlacesClient.CityLookup lookup = places.resolveCity(city);
        if (lookup.status() == PlacesClient.CityLookup.Status.NOT_FOUND) {
            // Only active registry cities have a home page (backlog §3.4); this
            // used to answer 200 with an empty rail for any word at all.
            throw SearchApiException.cityNotFound(city == null ? "" : city.trim());
        }
        PlacesClient.City canonical = lookup.city();
        boolean unchecked = lookup.status() == PlacesClient.CityLookup.Status.UNAVAILABLE;
        CityRef cityRef = new CityRef(canonical.slug(), canonical.name());
        String slug = canonical.slug();
        String label = canonical.name();

        // One call answers both questions: who holds the hero, and whether one
        // advertiser holds all of it (monetization derives that from inventory).
        // Placement scopes are city slugs (BE2-14 V6).
        PlacementClient.LivePlacements heroSlots = placements.live(PlacementClient.CITY_HOME_HERO, slug);
        boolean takenOver = heroSlots.takenOver();

        List<HomeSection> sections = new ArrayList<>();

        List<PropertySummary> hero = promoted(PlacementClient.CITY_HOME_HERO, slug, heroSlots);

        if (takenOver && !hero.isEmpty()) {
            sections.add(new HomeSection("takeover",
                    "Featured in " + label, "PROMOTED", hero));
            // Deliberately short. The advertiser bought the page; this exists so
            // the page is still navigable, not to compete with them.
            // Without the advertiser: repeating it under "also available" would
            // present a paid listing as an organic one.
            sections.add(new HomeSection("also-here", "Also available in " + label, "ORGANIC",
                    recentlyListed(slug, 4, heroSlots.listingIds())));
            return new HomePage(cityRef, true, sections, unchecked);
        }

        if (!hero.isEmpty()) {
            sections.add(new HomeSection("hero", "Featured in " + label, "PROMOTED", hero));
        }

        List<PropertySummary> featured = promoted(PlacementClient.CITY_HOME_FEATURED, slug,
                placements.live(PlacementClient.CITY_HOME_FEATURED, slug));
        if (!featured.isEmpty()) {
            sections.add(new HomeSection("featured", "Promoted in " + label, "PROMOTED", featured));
        }

        // Popularity, narrowed to this city. Trending is computed nationally, so
        // it is filtered rather than recomputed — the Redis counter is global.
        sections.add(trendingOrRecent(slug, "Trending in " + label, "Recently listed in " + label));

        return new HomePage(cityRef, false, sections, unchecked);
    }

    // -- helpers -------------------------------------------------------------

    /**
     * The live listings of a home surface, each with its {@code promotion}
     * block (BE2-15, §3.4): surface, position in the section, creative slot,
     * placement id and a WEB {@code promo} token, so the web counts home
     * impressions through the same beacon as every other paid card. A listing
     * monetization did not name a placement for (an older monetization) is
     * still shown, without a block, and so is never counted.
     */
    private List<PropertySummary> promoted(String surface, String scopeKey, PlacementClient.LivePlacements slots) {
        List<PropertySummary> listings = byIds(slots.listingIds());
        if (listings.isEmpty()) {
            return listings;
        }
        Map<String, PlacementClient.LivePlacement> byListing = new java.util.HashMap<>();
        slots.placements().forEach(p -> byListing.putIfAbsent(p.listingId().toString(), p));

        List<PropertySummary> out = new ArrayList<>(listings.size());
        for (PropertySummary listing : listings) {
            int position = out.size() + 1;
            PlacementClient.LivePlacement placement = byListing.get(listing.id());
            out.add(placement == null ? listing : listing.withPromotion(new Promotion(surface, position,
                    PromotedSurface.creativeSlot(surface, position), placement.placementId().toString(),
                    tokens.sign(placement.placementId(), surface, placement.listingId(), scopeKey, position,
                            PromotionTokens.Channel.WEB))));
        }
        return out;
    }

    /** Hydrates listing ids from the index, preserving the order given. */
    private List<PropertySummary> byIds(List<UUID> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        List<String> stringIds = ids.stream().map(UUID::toString).toList();

        Query query = Query.of(q -> q.bool(b -> b
                .filter(f -> f.terms(t -> t.field("id")
                        .terms(tv -> tv.value(stringIds.stream().map(FieldValue::of).toList()))))
                // A promoted listing that has since been taken down must not
                // appear just because the slot is still paid for.
                .filter(f -> f.term(t -> t.field("status").value(PropertyStatus.ACTIVE.name())))));

        SearchHits<PropertyDocument> hits = operations.search(
                new NativeQueryBuilder().withQuery(query).withMaxResults(stringIds.size()).build(),
                PropertyDocument.class);

        Map<String, PropertyDocument> byId = hits.getSearchHits().stream()
                .map(SearchHit::getContent)
                .collect(Collectors.toMap(PropertyDocument::getId, document -> document, (a, b) -> a));

        Set<String> seen = new LinkedHashSet<>();
        List<PropertySummary> ordered = new ArrayList<>();
        for (String id : stringIds) {
            PropertyDocument document = byId.get(id);
            if (document != null && seen.add(id)) {
                ordered.add(PropertySummaryMapper.toSummary(document));
            }
        }
        return ordered;
    }

    /**
     * Trending, or recent in its place (BE2-25, F-23, T-18). A trending rail
     * of two listings with a handful of views each says more about the
     * traffic than about the homes, so it is shown only once at least
     * {@code min-listings} live listings here have {@code min-views} views
     * over the week; until then the page shows what was listed recently.
     * Exactly one of the two, so the page keeps its shape either way.
     */
    private HomeSection trendingOrRecent(String citySlug, String trendingTitle, String recentTitle) {
        List<PropertySummary> trending = discoveryService.trendingThisWeek(citySlug, trendingMinViews,
                Math.max(RAIL_SIZE, trendingMinListings));
        if (trending.size() >= trendingMinListings) {
            return new HomeSection("trending", trendingTitle, "ORGANIC", trending);
        }
        return new HomeSection("recent", recentTitle, "ORGANIC", recentlyListed(citySlug, RAIL_SIZE));
    }

    private List<PropertySummary> recentlyListed(String city, int limit) {
        return recentlyListed(city, limit, List.of());
    }

    private List<PropertySummary> recentlyListed(String city, int limit, List<UUID> excluded) {
        List<FieldValue> excludedIds = excluded.stream().map(id -> FieldValue.of(id.toString())).toList();
        Query query = Query.of(q -> q.bool(b -> {
            b.filter(f -> f.term(t -> t.field("status").value(PropertyStatus.ACTIVE.name())));
            if (!excludedIds.isEmpty()) {
                b.mustNot(m -> m.terms(t -> t.field("id").terms(tv -> tv.value(excludedIds))));
            }
            if (city != null && !city.isBlank()) {
                b.filter(queryBuilder.cityFilter(city));
            }
            return b;
        }));

        SearchHits<PropertyDocument> hits = operations.search(
                new NativeQueryBuilder()
                        .withQuery(query)
                        .withSort(co.elastic.clients.elasticsearch._types.SortOptions.of(
                                s -> s.field(f -> f.field("publishedAt")
                                        .order(co.elastic.clients.elasticsearch._types.SortOrder.Desc))))
                        .withMaxResults(limit)
                        .build(),
                PropertyDocument.class);

        return hits.getSearchHits().stream()
                .map(SearchHit::getContent)
                .map(PropertySummaryMapper::toSummary)
                .toList();
    }

}
