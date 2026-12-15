package com.nivas.analytics;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.elasticsearch.client.elc.ElasticsearchAggregation;
import org.springframework.data.elasticsearch.client.elc.ElasticsearchAggregations;
import org.springframework.data.elasticsearch.client.elc.NativeQueryBuilder;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.SearchHits;
import org.springframework.stereotype.Service;

import com.nivas.analytics.dto.AnalyticsDtos.MarketComparison;
import com.nivas.catalog.domain.Property;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.search.document.PropertyDocument;

import co.elastic.clients.elasticsearch._types.aggregations.Aggregation;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;

/**
 * Where a listing's price sits among comparable ones.
 *
 * <p>The most useful thing a portal can tell a seller with a listing nobody is
 * enquiring about, and it needs no data the platform does not already have.
 *
 * <p>Percentiles rather than a mean. Property prices are heavily right-skewed —
 * a couple of penthouses drag an average far above what a typical buyer sees —
 * so the median and quartiles describe the market a listing actually competes
 * in, and the mean does not.
 */
@Service
public class MarketComparisonService {

    private static final Logger log = LoggerFactory.getLogger(MarketComparisonService.class);

    /** Below this, percentiles describe the sample rather than the market. */
    private static final long MINIMUM_SAMPLE = 3;

    private final ElasticsearchOperations operations;

    public MarketComparisonService(ElasticsearchOperations operations) {
        this.operations = operations;
    }

    public MarketComparison compare(Property property) {
        if (property.getPrice() == null) {
            return null;
        }

        /*
         * Comparable means same city, same listing type, same bedroom count —
         * the axes a buyer actually filters on. Comparing a 1 BHK rental against
         * villas for sale would produce a number that is technically accurate and
         * completely useless.
         */
        Query comparable = Query.of(q -> q.bool(b -> {
            b.filter(f -> f.term(t -> t.field("status").value(PropertyStatus.ACTIVE.name())));
            b.filter(f -> f.term(t -> t.field("listingType").value(property.getListingType().name())));
            if (property.getCity() != null) {
                b.filter(f -> f.term(t -> t.field("city").value(property.getCity().toLowerCase())));
            }
            if (property.getBedrooms() != null) {
                b.filter(f -> f.term(t -> t.field("bedrooms").value(property.getBedrooms())));
            }
            // The listing must not be compared against itself.
            b.mustNot(f -> f.term(t -> t.field("id").value(property.getId().toString())));
            return b;
        }));

        try {
            SearchHits<PropertyDocument> hits = operations.search(
                    new NativeQueryBuilder()
                            .withQuery(comparable)
                            .withAggregation("priceRanks", Aggregation.of(a -> a.percentiles(p -> p
                                    .field("price")
                                    // Unkeyed, so the result arrives as typed
                                    // doubles rather than a map of formatted
                                    // strings that would need parsing back.
                                    .keyed(false)
                                    .percents(25.0, 50.0, 75.0))))
                            .withMaxResults(0)
                            .withTrackTotalHits(true)
                            .build(),
                    PropertyDocument.class);

            long comparables = hits.getTotalHits();
            if (comparables < MINIMUM_SAMPLE) {
                return new MarketComparison(comparables, property.getPrice(), null, null, null, null,
                        "Not enough comparable listings nearby to say yet.");
            }

            Map<Double, Double> ranks = readPercentiles(hits);
            BigDecimal median = scaled(ranks.get(50.0));
            BigDecimal lower = scaled(ranks.get(25.0));
            BigDecimal upper = scaled(ranks.get(75.0));

            Integer position = positionOf(property.getPrice(), lower, median, upper);

            return new MarketComparison(comparables, property.getPrice(), median, lower, upper,
                    position, verdict(position, comparables));

        } catch (RuntimeException ex) {
            // A dashboard panel is not worth failing the page for.
            log.warn("Market comparison failed for listing {}", property.getId(), ex);
            return null;
        }
    }

    /** Percentile to value, e.g. 50.0 to the median price. */
    private Map<Double, Double> readPercentiles(SearchHits<PropertyDocument> hits) {
        if (!hits.hasAggregations()
                || !(hits.getAggregations() instanceof ElasticsearchAggregations container)) {
            return Map.of();
        }
        ElasticsearchAggregation aggregation = container.get("priceRanks");
        if (aggregation == null || !aggregation.aggregation().getAggregate().isTdigestPercentiles()) {
            return Map.of();
        }

        var values = aggregation.aggregation().getAggregate().tdigestPercentiles().values();
        if (!values.isArray()) {
            return Map.of();
        }

        Map<Double, Double> byPercentile = new java.util.LinkedHashMap<>();
        values.array().forEach(item -> {
            if (item.value() != null) {
                byPercentile.put(item.key(), item.value());
            }
        });
        return byPercentile;
    }

    /**
     * Roughly where the price falls, interpolated between the quartiles.
     *
     * <p>Approximate on purpose. Computing an exact rank would mean pulling every
     * comparable price back; the quartiles already answer the only question being
     * asked, which is "am I dear or cheap".
     */
    private static Integer positionOf(BigDecimal price, BigDecimal lower, BigDecimal median,
            BigDecimal upper) {
        if (lower == null || median == null || upper == null) {
            return null;
        }
        double value = price.doubleValue();

        if (value <= lower.doubleValue()) {
            return 12;
        }
        if (value <= median.doubleValue()) {
            return (int) Math.round(25 + 25 * ratio(value, lower, median));
        }
        if (value <= upper.doubleValue()) {
            return (int) Math.round(50 + 25 * ratio(value, median, upper));
        }
        return 88;
    }

    private static double ratio(double value, BigDecimal from, BigDecimal to) {
        double span = to.doubleValue() - from.doubleValue();
        return span <= 0 ? 0 : (value - from.doubleValue()) / span;
    }

    /** Plain language, because a percentile alone is not advice. */
    private static String verdict(Integer position, long comparables) {
        if (position == null) {
            return "Not enough comparable listings nearby to say yet.";
        }
        String basis = " against %d comparable listing%s nearby."
                .formatted(comparables, comparables == 1 ? "" : "s");

        if (position >= 80) {
            return "Priced above most similar listings" + basis
                    + " Expect fewer enquiries unless the photos and description justify it.";
        }
        if (position >= 60) {
            return "Priced a little above the middle of the market" + basis;
        }
        if (position >= 40) {
            return "Priced around the middle of the market" + basis;
        }
        if (position >= 20) {
            return "Priced below the middle of the market" + basis
                    + " That should draw enquiries.";
        }
        return "Among the cheapest similar listings" + basis
                + " Worth checking the price is right.";
    }

    private static BigDecimal scaled(Double value) {
        if (value == null || value.isNaN() || value.isInfinite()) {
            return null;
        }
        return BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP);
    }
}
