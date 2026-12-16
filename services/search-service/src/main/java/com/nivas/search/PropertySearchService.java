package com.nivas.search;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.elasticsearch.client.elc.ElasticsearchAggregation;
import org.springframework.data.elasticsearch.client.elc.ElasticsearchAggregations;
import org.springframework.data.elasticsearch.client.elc.NativeQuery;
import org.springframework.data.elasticsearch.client.elc.NativeQueryBuilder;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.SearchHit;
import org.springframework.data.elasticsearch.core.SearchHits;
import org.springframework.stereotype.Service;

import com.nivas.common.PageResponse;
import com.nivas.config.NivasProperties;
import com.nivas.places.PlacesClient;
import com.nivas.web.SearchApiException;
import com.nivas.search.document.PropertyDocument;
import com.nivas.search.dto.SearchDtos.FacetBucket;
import com.nivas.search.dto.SearchDtos.PriceStats;
import com.nivas.search.dto.SearchDtos.PropertySummary;
import com.nivas.search.dto.SearchDtos.SearchRequest;
import com.nivas.search.dto.SearchDtos.SearchResponse;
import com.nivas.search.dto.SearchDtos.SortOption;

import co.elastic.clients.elasticsearch._types.aggregations.Aggregate;
import co.elastic.clients.elasticsearch._types.aggregations.StatsAggregate;
import co.elastic.clients.elasticsearch._types.aggregations.StringTermsBucket;

@Service
public class PropertySearchService {

    private static final Logger log = LoggerFactory.getLogger(PropertySearchService.class);

    /** Elasticsearch's default index.max_result_window; the index does not raise it. */
    static final int MAX_RESULT_WINDOW = 10_000;

    private final ElasticsearchOperations operations;
    private final PropertyQueryBuilder queryBuilder;
    private final NivasProperties properties;
    private final PlacesClient places;

    public PropertySearchService(ElasticsearchOperations operations, PropertyQueryBuilder queryBuilder,
            NivasProperties properties, PlacesClient places) {
        this.operations = operations;
        this.queryBuilder = queryBuilder;
        this.properties = properties;
        this.places = places;
    }

    /**
     * The checks every caller of the search query shares (organic search and the
     * promoted serve API, which must answer the same 400s): consistent ranges,
     * a sane geo box, and a page inside the result window.
     */
    public void validate(SearchRequest request) {
        request.requireValidGeo();
        request.requireConsistentRanges();
        int size = effectiveSize(request);
        // Elasticsearch refuses from + size past index.max_result_window; that
        // used to come back as a 500 (API-12).
        if ((long) (request.pageOrDefault() + 1) * size > MAX_RESULT_WINDOW) {
            throw SearchApiException.resultWindowExceeded(("Only the first %,d results can be paged through. "
                    + "Narrow the search with a filter instead.").formatted(MAX_RESULT_WINDOW));
        }
    }

    /**
     * The same request with its city as the canonical slug when the places
     * directory knows the spelling (name, slug, any case). Unknown spellings are
     * left alone: the query still matches them by name.
     */
    public SearchRequest withCanonicalCity(SearchRequest request) {
        if (request.city() == null || request.city().isBlank()) {
            return request;
        }
        return places.knownCity(request.city())
                .map(city -> SearchRequestBuilder.from(request).city(city.slug()).build())
                .orElse(request);
    }

    private int effectiveSize(SearchRequest request) {
        return Math.min(request.sizeOrDefault(properties.search().defaultPageSize()),
                properties.search().maxPageSize());
    }

    public SearchResponse search(SearchRequest original) {
        long startedAt = System.nanoTime();

        validate(original);
        SearchRequest request = withCanonicalCity(original);
        int size = effectiveSize(request);
        int page = request.pageOrDefault();

        NativeQueryBuilder builder = new NativeQueryBuilder()
                .withQuery(queryBuilder.build(request))
                .withSort(queryBuilder.sortOptions(request))
                .withPageable(PageRequest.of(page, size))
                // Without this Elasticsearch stops counting at 10 000 and the UI
                // would show "10000+" forever. Accuracy here is cheap and the
                // result count is a headline number on the page.
                .withTrackTotalHits(true);

        queryBuilder.aggregations().forEach(builder::withAggregation);

        NativeQuery query = builder.build();
        SearchHits<PropertyDocument> hits = operations.search(query, PropertyDocument.class);

        boolean sortedByDistance = request.effectiveSort() == SortOption.DISTANCE && request.hasGeoPoint();
        List<PropertySummary> results = hits.getSearchHits().stream()
                .map(hit -> PropertySummaryMapper.fromHit(hit, sortedByDistance))
                .toList();

        long tookMillis = (System.nanoTime() - startedAt) / 1_000_000;
        Aggregations aggregations = readAggregations(hits);

        return new SearchResponse(
                PageResponse.of(results, page, size, hits.getTotalHits()),
                aggregations.facets(),
                aggregations.priceStats(),
                tookMillis);
    }

    // -- aggregation parsing -------------------------------------------------

    private record Aggregations(Map<String, List<FacetBucket>> facets, PriceStats priceStats) {
    }

    private Aggregations readAggregations(SearchHits<PropertyDocument> hits) {
        if (!hits.hasAggregations() || !(hits.getAggregations() instanceof ElasticsearchAggregations container)) {
            return new Aggregations(Map.of(PropertyQueryBuilder.LOCALITIES_FACET, List.of()), PriceStats.EMPTY);
        }

        Map<String, ElasticsearchAggregation> byName = container.aggregationsAsMap();
        Map<String, List<FacetBucket>> facets = new LinkedHashMap<>();
        StatsAggregate stats = null;
        BigDecimal median = null;
        // Always present, even when empty: the web renders locality chips from it.
        facets.put(PropertyQueryBuilder.LOCALITIES_FACET, List.of());

        for (Map.Entry<String, ElasticsearchAggregation> entry : byName.entrySet()) {
            Aggregate aggregate = entry.getValue().aggregation().getAggregate();

            if (aggregate.isStats()) {
                stats = aggregate.stats();
                continue;
            }
            if (PropertyQueryBuilder.PRICE_MEDIAN.equals(entry.getKey())) {
                median = toMedian(aggregate);
                continue;
            }
            if (PropertyQueryBuilder.LOCALITIES_FACET.equals(entry.getKey())) {
                facets.put(entry.getKey(), toLocalityBuckets(aggregate));
                continue;
            }

            List<FacetBucket> buckets = toBuckets(aggregate);
            if (!buckets.isEmpty()) {
                facets.put(entry.getKey(), buckets);
            }
        }

        return new Aggregations(facets, toPriceStats(stats, median));
    }

    /** Locality buckets: key = global slug, plus the city-relative slug and the name. */
    private static List<FacetBucket> toLocalityBuckets(Aggregate aggregate) {
        if (!aggregate.isSterms()) {
            return List.of();
        }
        List<FacetBucket> buckets = new ArrayList<>();
        for (StringTermsBucket bucket : aggregate.sterms().buckets().array()) {
            String key = bucket.key().stringValue();
            String urlSlug = firstKey(bucket.aggregations().get(PropertyQueryBuilder.LOCALITY_URL_SLUG));
            String name = firstKey(bucket.aggregations().get(PropertyQueryBuilder.LOCALITY_NAME));
            buckets.add(new FacetBucket(key, name == null ? key : name, bucket.docCount(),
                    urlSlug == null ? key : urlSlug));
        }
        return buckets;
    }

    private static String firstKey(Aggregate aggregate) {
        if (aggregate == null || !aggregate.isSterms() || aggregate.sterms().buckets().array().isEmpty()) {
            return null;
        }
        return aggregate.sterms().buckets().array().get(0).key().stringValue();
    }

    private static BigDecimal toMedian(Aggregate aggregate) {
        if (!aggregate.isTdigestPercentiles()) {
            return null;
        }
        var percentiles = aggregate.tdigestPercentiles().values();
        Double value = null;
        if (percentiles.isKeyed()) {
            String raw = percentiles.keyed().get("50.0");
            value = raw == null ? null : parseDouble(raw);
        } else if (!percentiles.array().isEmpty()) {
            value = percentiles.array().get(0).value();
        }
        if (value == null || value.isNaN() || value.isInfinite()) {
            return null;
        }
        return BigDecimal.valueOf(value).setScale(0, RoundingMode.HALF_UP);
    }

    private static Double parseDouble(String raw) {
        try {
            return Double.valueOf(raw);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Terms aggregations come back as one of three concrete types depending on the
     * mapped field type — string, long or double — and a boolean field aggregates
     * as long. Rather than assume, each variant is handled and the key normalised
     * back to a string the UI can use verbatim.
     */
    private List<FacetBucket> toBuckets(Aggregate aggregate) {
        if (aggregate.isSterms()) {
            return map(aggregate.sterms().buckets().array(),
                    bucket -> new FacetBucket(
                            bucket.key().stringValue(),
                            humanise(bucket.key().stringValue()),
                            bucket.docCount()));
        }
        if (aggregate.isLterms()) {
            return map(aggregate.lterms().buckets().array(),
                    bucket -> {
                        String key = bucket.keyAsString() != null
                                ? bucket.keyAsString()
                                : String.valueOf(bucket.key());
                        return new FacetBucket(key, humanise(key), bucket.docCount());
                    });
        }
        if (aggregate.isDterms()) {
            return map(aggregate.dterms().buckets().array(),
                    bucket -> {
                        String key = bucket.keyAsString() != null
                                ? bucket.keyAsString()
                                : String.valueOf((long) bucket.key());
                        return new FacetBucket(key, humanise(key), bucket.docCount());
                    });
        }
        return List.of();
    }

    private static <T> List<FacetBucket> map(List<T> buckets, Function<T, FacetBucket> mapper) {
        List<FacetBucket> mapped = new ArrayList<>(buckets.size());
        buckets.forEach(bucket -> mapped.add(mapper.apply(bucket)));
        return mapped;
    }

    private static PriceStats toPriceStats(StatsAggregate stats, BigDecimal median) {
        if (stats == null || stats.count() == 0) {
            return PriceStats.EMPTY;
        }
        return new PriceStats(
                scaled(stats.min()),
                scaled(stats.max()),
                scaled(stats.avg()),
                median);
    }

    private static BigDecimal scaled(Double value) {
        if (value == null || value.isNaN() || value.isInfinite()) {
            return null;
        }
        return PropertySummaryMapper.plain(BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP));
    }

    /** {@code SEMI_FURNISHED} to {@code Semi furnished}, so the UI needs no lookup table. */
    private static String humanise(String key) {
        if (key == null || key.isBlank() || !key.equals(key.toUpperCase())) {
            return key;
        }
        String spaced = key.replace('_', ' ').toLowerCase();
        return Character.toUpperCase(spaced.charAt(0)) + spaced.substring(1);
    }
}
