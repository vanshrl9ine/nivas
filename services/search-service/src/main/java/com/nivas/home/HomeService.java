package com.nivas.home;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.data.elasticsearch.client.elc.NativeQueryBuilder;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.SearchHit;
import org.springframework.data.elasticsearch.core.SearchHits;
import org.springframework.stereotype.Service;

import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.home.dto.HomeDtos.HomePage;
import com.nivas.home.dto.HomeDtos.HomeSection;
import com.nivas.placement.PlacementClient;
import com.nivas.search.PropertyDiscoveryService;
import com.nivas.search.PropertySummaryMapper;
import com.nivas.search.document.PropertyDocument;
import com.nivas.search.dto.SearchDtos.PropertySummary;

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

    public HomeService(PlacementClient placements, PropertyDiscoveryService discoveryService,
            ElasticsearchOperations operations) {
        this.placements = placements;
        this.discoveryService = discoveryService;
        this.operations = operations;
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

        List<PropertySummary> hero = byIds(
                placements.live(PlacementClient.NATIONAL_HOME_HERO, null).listingIds());
        if (!hero.isEmpty()) {
            sections.add(new HomeSection("hero", "Featured across India", "PROMOTED", hero));
        }

        List<PropertySummary> trending = discoveryService.trending(RAIL_SIZE);
        if (!trending.isEmpty()) {
            sections.add(new HomeSection("trending", "Trending today", "ORGANIC", trending));
        }

        sections.add(new HomeSection("recent", "Recently listed", "ORGANIC",
                recentlyListed(null, RAIL_SIZE)));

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
        String display = city == null ? "" : city.trim();
        // Section headings are read by people. The city arrives from a URL path,
        // so it is usually lowercase, and "Featured in pune" is what a client
        // renders unless the label is made presentable here.
        String label = titleCase(display);
        // One call answers both questions: who holds the hero, and whether one
        // advertiser holds all of it (monetization derives that from inventory).
        PlacementClient.LivePlacements heroSlots = placements.live(PlacementClient.CITY_HOME_HERO, display);
        boolean takenOver = heroSlots.takenOver();

        List<HomeSection> sections = new ArrayList<>();

        List<PropertySummary> hero = byIds(heroSlots.listingIds());

        if (takenOver && !hero.isEmpty()) {
            sections.add(new HomeSection("takeover",
                    "Featured in " + label, "PROMOTED", hero));
            // Deliberately short. The advertiser bought the page; this exists so
            // the page is still navigable, not to compete with them.
            // Without the advertiser: repeating it under "also available" would
            // present a paid listing as an organic one.
            sections.add(new HomeSection("also-here", "Also available in " + label, "ORGANIC",
                    recentlyListed(display, 4, heroSlots.listingIds())));
            return new HomePage(display, true, sections);
        }

        if (!hero.isEmpty()) {
            sections.add(new HomeSection("hero", "Featured in " + label, "PROMOTED", hero));
        }

        List<PropertySummary> featured = byIds(
                placements.live(PlacementClient.CITY_HOME_FEATURED, display).listingIds());
        if (!featured.isEmpty()) {
            sections.add(new HomeSection("featured", "Promoted in " + label, "PROMOTED", featured));
        }

        // Popularity, narrowed to this city. Trending is computed nationally, so
        // it is filtered rather than recomputed — the Redis counter is global.
        List<PropertySummary> trending = discoveryService.trending(RAIL_SIZE * 3).stream()
                .filter(summary -> display.equalsIgnoreCase(summary.city()))
                .limit(RAIL_SIZE)
                .toList();
        if (!trending.isEmpty()) {
            sections.add(new HomeSection("trending", "Trending in " + label, "ORGANIC", trending));
        }

        sections.add(new HomeSection("recent", "Recently listed in " + label, "ORGANIC",
                recentlyListed(display, RAIL_SIZE)));

        return new HomePage(display, false, sections);
    }

    // -- helpers -------------------------------------------------------------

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
                b.filter(f -> f.term(t -> t.field("city").value(city.trim().toLowerCase())));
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

    /**
     * "pune" to "Pune", "new delhi" to "New Delhi".
     *
     * <p>Only for display. Every lookup still uses the lowercase key, because
     * that is how placements are stored and how the index is queried.
     */
    private static String titleCase(String value) {
        if (value.isEmpty()) {
            return value;
        }
        StringBuilder out = new StringBuilder(value.length());
        boolean startOfWord = true;
        for (char ch : value.toCharArray()) {
            out.append(startOfWord ? Character.toUpperCase(ch) : Character.toLowerCase(ch));
            startOfWord = ch == ' ' || ch == '-';
        }
        return out.toString();
    }

}
