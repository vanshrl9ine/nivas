package com.nivas.relax;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import org.springframework.data.elasticsearch.client.elc.ElasticsearchAggregations;
import org.springframework.data.elasticsearch.client.elc.NativeQuery;
import org.springframework.data.elasticsearch.client.elc.NativeQueryBuilder;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.SearchHits;
import org.springframework.stereotype.Service;

import com.nivas.contracts.listing.SellerType;
import com.nivas.places.PlacesClient;
import com.nivas.places.PlacesClient.Locality;
import com.nivas.relax.RelaxationDtos.NearbyCount;
import com.nivas.relax.RelaxationDtos.Relaxations;
import com.nivas.relax.RelaxationDtos.RemoveFilter;
import com.nivas.relax.RelaxationDtos.WidenBudget;
import com.nivas.search.PropertyQueryBuilder;
import com.nivas.search.PropertySearchService;
import com.nivas.search.SearchRequestBuilder;
import com.nivas.search.document.PropertyDocument;
import com.nivas.search.dto.SearchDtos.SearchRequest;
import com.nivas.stats.PlaceStatsService;

import co.elastic.clients.elasticsearch._types.aggregations.Aggregate;
import co.elastic.clients.elasticsearch._types.aggregations.Aggregation;

/**
 * Help for a search with few or no results (F-18): which single filter to drop,
 * what a 20 % larger budget would find, and the same search in the nearest
 * localities, each with the number of homes it would show.
 *
 * <p>Every count is the total {@code /search} would return for the changed
 * request, because it is built by the same query builder from the same request
 * with one thing changed; so the number on a chip is the number on the page
 * after clicking it. All counts go to Elasticsearch in one {@code msearch} of at
 * most {@value #MAX_COUNTS} searches: the request itself, the wider budget, the
 * nearby localities (one search, bucketed by locality) and as many filter
 * removals as fit, in the order below.
 */
@Service
public class RelaxationService {

    /** The most count searches one call runs (backlog §3.12). */
    public static final int MAX_COUNTS = 6;
    /** "Widen budget" is this much more than the given {@code maxPrice}. */
    static final BigDecimal WIDEN_FACTOR = new BigDecimal("1.2");
    /** Nearby localities offered at most. */
    static final int MAX_NEARBY = 5;

    private final ElasticsearchOperations operations;
    private final PropertyQueryBuilder queryBuilder;
    private final PropertySearchService searchService;
    private final PlacesClient places;
    private final PlaceStatsService placeStats;

    public RelaxationService(ElasticsearchOperations operations, PropertyQueryBuilder queryBuilder,
            PropertySearchService searchService, PlacesClient places, PlaceStatsService placeStats) {
        this.operations = operations;
        this.queryBuilder = queryBuilder;
        this.searchService = searchService;
        this.places = places;
        this.placeStats = placeStats;
    }

    /** A filter the request has, how to drop it, and what to call it. */
    record Removal(String param, String label, UnaryOperator<SearchRequestBuilder> drop) {
    }

    public Relaxations relax(SearchRequest original) {
        searchService.validate(original);
        SearchRequest request = searchService.withCanonicalCity(original);

        List<NativeQuery> queries = new ArrayList<>();
        queries.add(count(request));

        BigDecimal widenedMax = null;
        int widenAt = -1;
        if (request.maxPrice() != null && request.maxPrice().signum() > 0) {
            widenedMax = request.maxPrice().multiply(WIDEN_FACTOR).setScale(0, RoundingMode.HALF_UP);
            widenAt = queries.size();
            queries.add(count(SearchRequestBuilder.from(request).maxPrice(widenedMax).build()));
        }

        List<PlaceStatsService.Candidate> nearby = nearbyCandidates(request);
        int nearbyAt = -1;
        if (!nearby.isEmpty()) {
            nearbyAt = queries.size();
            List<String> slugs = nearby.stream().map(c -> c.locality().slug()).toList();
            NativeQueryBuilder byLocality = countBuilder(
                    SearchRequestBuilder.from(request).localitySlugs(slugs).build());
            byLocality.withAggregation("localities", Aggregation.of(a -> a
                    .terms(t -> t.field("localitySlug").size(slugs.size()))));
            queries.add(byLocality.build());
        }

        List<Removal> removals = new ArrayList<>();
        for (Removal removal : removals(request)) {
            if (queries.size() >= MAX_COUNTS) {
                break;
            }
            removals.add(removal);
            queries.add(count(removal.drop().apply(SearchRequestBuilder.from(request)).build()));
        }

        List<SearchHits<PropertyDocument>> results = operations.multiSearch(queries, PropertyDocument.class);
        long total = results.get(0).getTotalHits();

        WidenBudget widen = null;
        if (widenAt >= 0 && results.get(widenAt).getTotalHits() > total) {
            widen = new WidenBudget(widenedMax, results.get(widenAt).getTotalHits());
        }

        List<NearbyCount> nearbyCounts = new ArrayList<>();
        if (nearbyAt >= 0) {
            Map<String, Long> counts = localityCounts(results.get(nearbyAt));
            for (PlaceStatsService.Candidate candidate : nearby) {
                Locality l = candidate.locality();
                long found = counts.getOrDefault(l.slug(), 0L);
                if (found > 0) {
                    nearbyCounts.add(new NearbyCount(l.slug(), l.urlSlug(), l.name(), found));
                }
            }
        }

        List<RemoveFilter> removeFilters = new ArrayList<>();
        int first = queries.size() - removals.size();
        for (int i = 0; i < removals.size(); i++) {
            long found = results.get(first + i).getTotalHits();
            // A chip that shows no more homes than the page already has helps nobody.
            if (found > total) {
                removeFilters.add(new RemoveFilter(removals.get(i).param(), removals.get(i).label(), found));
            }
        }
        return new Relaxations(total, removeFilters, widen, nearbyCounts);
    }

    /**
     * The same search in the nearest localities: offered only when the request
     * names exactly one locality the directory can place.
     */
    private List<PlaceStatsService.Candidate> nearbyCandidates(SearchRequest request) {
        if (request.localitySlugs() == null || request.localitySlugs().size() != 1) {
            return List.of();
        }
        return places.locality(request.city(), request.localitySlugs().get(0))
                .map(origin -> placeStats.nearest(origin, MAX_NEARBY))
                .orElse(List.of());
    }

    /** The filters this request has that could be dropped, most useful first. */
    static List<Removal> removals(SearchRequest r) {
        List<Removal> removals = new ArrayList<>();
        if (notEmpty(r.bedrooms())) {
            removals.add(new Removal("bedrooms", bedroomsLabel(r.bedrooms()), b -> b.bedrooms((List<Short>) null)));
        }
        if (r.maxPrice() != null) {
            removals.add(new Removal("maxPrice", "Under " + rupees(r.maxPrice()), b -> b.maxPrice(null)));
        }
        if (notEmpty(r.propertyTypes())) {
            removals.add(new Removal("propertyTypes", join(r.propertyTypes(), Enum::name),
                    b -> b.propertyTypes((List<com.nivas.contracts.listing.PropertyType>) null)));
        }
        if (notEmpty(r.furnishing())) {
            removals.add(new Removal("furnishing", join(r.furnishing(), Enum::name), b -> b.furnishing(null)));
        }
        if (r.sellerType() != null) {
            removals.add(new Removal("sellerType", r.sellerType() == SellerType.OWNER ? "Owner only" : "Agents only",
                    b -> b.sellerType(null)));
        }
        if (r.minPrice() != null) {
            removals.add(new Removal("minPrice", "Over " + rupees(r.minPrice()), b -> b.minPrice(null)));
        }
        if (notEmpty(r.amenities())) {
            removals.add(new Removal("amenities", join(r.amenities(), Enum::name),
                    b -> b.amenities((List<com.nivas.contracts.listing.Amenity>) null)));
        }
        if (r.tenantPreference() != null) {
            removals.add(new Removal("tenantPreference", humanise(r.tenantPreference().name()),
                    b -> b.tenantPreference(null)));
        }
        if (notEmpty(r.possessionStatuses())) {
            removals.add(new Removal("possessionStatuses", join(r.possessionStatuses(), Enum::name),
                    b -> b.possessionStatuses((List<com.nivas.contracts.listing.PossessionStatus>) null)));
        }
        if (r.minAreaSqft() != null) {
            removals.add(new Removal("minAreaSqft", "Over " + r.minAreaSqft() + " sq ft",
                    b -> b.areaSqft(null, r.maxAreaSqft())));
        }
        if (r.maxAreaSqft() != null) {
            removals.add(new Removal("maxAreaSqft", "Under " + r.maxAreaSqft() + " sq ft",
                    b -> b.areaSqft(r.minAreaSqft(), null)));
        }
        if (Boolean.TRUE.equals(r.verifiedOnly())) {
            removals.add(new Removal("verifiedOnly", "Verified only", b -> b.verifiedOnly((Boolean) null)));
        }
        if (Boolean.TRUE.equals(r.reraApprovedOnly())) {
            removals.add(new Removal("reraApprovedOnly", "RERA approved", b -> b.reraApprovedOnly(null)));
        }
        if (Boolean.TRUE.equals(r.priceReducedOnly())) {
            removals.add(new Removal("priceReducedOnly", "Price reduced", b -> b.priceReducedOnly((Boolean) null)));
        }
        return removals;
    }

    private NativeQuery count(SearchRequest request) {
        return countBuilder(request).build();
    }

    /** No hits, an exact total: what a count needs. */
    private NativeQueryBuilder countBuilder(SearchRequest request) {
        return new NativeQueryBuilder().withQuery(queryBuilder.build(request)).withMaxResults(0)
                .withTrackTotalHits(true);
    }

    private static Map<String, Long> localityCounts(SearchHits<PropertyDocument> hits) {
        Map<String, Long> counts = new HashMap<>();
        if (hits.hasAggregations() && hits.getAggregations() instanceof ElasticsearchAggregations container
                && container.get("localities") != null) {
            Aggregate aggregate = container.get("localities").aggregation().getAggregate();
            if (aggregate.isSterms()) {
                aggregate.sterms().buckets().array().forEach(b -> counts.put(b.key().stringValue(), b.docCount()));
            }
        }
        return counts;
    }

    /** "3 BHK", "2, 3 BHK", "4+ BHK" (4 means 4 or more, as on {@code /search}). */
    static String bedroomsLabel(List<Short> bedrooms) {
        List<String> parts = bedrooms.stream().filter(b -> b != null).distinct().sorted()
                .map(b -> b >= 4 ? "4+" : String.valueOf(b)).distinct().toList();
        return String.join(", ", parts) + " BHK";
    }

    /** Rupees with Indian digit grouping: ₹40,000, ₹1,50,00,000. */
    static String rupees(BigDecimal amount) {
        String digits = amount.setScale(0, RoundingMode.HALF_UP).toBigInteger().abs().toString();
        StringBuilder grouped = new StringBuilder();
        int length = digits.length();
        if (length <= 3) {
            grouped.append(digits);
        } else {
            String head = digits.substring(0, length - 3);
            for (int i = 0; i < head.length(); i++) {
                if (i > 0 && (head.length() - i) % 2 == 0) {
                    grouped.append(',');
                }
                grouped.append(head.charAt(i));
            }
            grouped.append(',').append(digits.substring(length - 3));
        }
        return "₹" + grouped;
    }

    private static <T> String join(List<T> values, Function<T, String> name) {
        return String.join(", ", values.stream().map(name).map(RelaxationService::humanise).distinct().toList());
    }

    /** {@code SEMI_FURNISHED} → {@code Semi furnished}. */
    static String humanise(String key) {
        String spaced = key.replace('_', ' ').toLowerCase(Locale.ROOT);
        return Character.toUpperCase(spaced.charAt(0)) + spaced.substring(1);
    }

    private static boolean notEmpty(List<?> list) {
        return list != null && !list.isEmpty();
    }
}
