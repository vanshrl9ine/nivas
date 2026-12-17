package com.nivas.seo;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.elasticsearch.client.elc.ElasticsearchAggregation;
import org.springframework.data.elasticsearch.client.elc.ElasticsearchAggregations;
import org.springframework.data.elasticsearch.client.elc.NativeQueryBuilder;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.SearchHits;
import org.springframework.stereotype.Service;

import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.search.PropertySummaryMapper;
import com.nivas.search.document.PropertyDocument;
import com.nivas.web.SearchApiException;

import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.aggregations.Aggregate;
import co.elastic.clients.elasticsearch._types.aggregations.Aggregation;
import co.elastic.clients.elasticsearch._types.aggregations.CompositeAggregate;
import co.elastic.clients.elasticsearch._types.aggregations.CompositeAggregationSource;
import co.elastic.clients.elasticsearch._types.aggregations.CompositeBucket;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.util.NamedValue;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The sitemap buckets feed (backlog §3.4, BE2-03): ACTIVE listings grouped by
 * listing type, property type, bedrooms, seller type, city and locality, with
 * a count, the lowest price and the latest change.
 *
 * <p>The web rolls these up into city, locality and landing-page counts for its
 * sitemaps and index thresholds; the backend stays URL-agnostic. A composite
 * aggregation pages through every combination with a stable order, so a crawl
 * of the whole feed sees each bucket exactly once however many there are. The
 * cursor is the aggregation's {@code after_key}, encoded so clients treat it
 * as opaque.
 */
@Service
public class SitemapBucketsService {

    static final String AGGREGATION = "buckets";
    private static final List<String> KEYS = List.of(
            "listingType", "propertyType", "bedrooms", "sellerType", "citySlug", "localitySlug");
    /** Keys that may be absent on a document: bedrooms on a plot, locality, a pre-backfill seller type. */
    private static final List<String> MAY_BE_MISSING = List.of("bedrooms", "sellerType", "localitySlug");

    private static final ObjectMapper JSON = new ObjectMapper();

    private final ElasticsearchOperations operations;
    private final int pageSize;

    public SitemapBucketsService(ElasticsearchOperations operations,
            @Value("${nivas.search.sitemap-bucket-page-size:1000}") int pageSize) {
        this.operations = operations;
        this.pageSize = pageSize;
    }

    public BucketPage page(String after) {
        Map<String, FieldValue> afterKey = decode(after);

        List<NamedValue<CompositeAggregationSource>> sources = new ArrayList<>();
        for (String key : KEYS) {
            boolean missing = MAY_BE_MISSING.contains(key);
            sources.add(NamedValue.of(key, CompositeAggregationSource.of(s -> s.terms(t -> {
                t.field(key);
                if (missing) {
                    t.missingBucket(true);
                }
                return t;
            }))));
        }

        Aggregation composite = Aggregation.of(a -> a
                .composite(c -> {
                    c.size(pageSize).sources(sources);
                    if (afterKey != null) {
                        c.after(afterKey);
                    }
                    return c;
                })
                .aggregations("minPrice", sub -> sub.min(m -> m.field("price")))
                .aggregations("lastModified", sub -> sub.max(m -> m.field("updatedAt")))
                .aggregations("localityUrlSlug", sub -> sub.terms(t -> t.field("localityUrlSlug").size(1))));

        Query active = Query.of(q -> q.term(t -> t.field("status").value(PropertyStatus.ACTIVE.name())));
        SearchHits<PropertyDocument> hits = operations.search(new NativeQueryBuilder()
                .withQuery(active)
                .withAggregation(AGGREGATION, composite)
                .withMaxResults(0)
                .build(), PropertyDocument.class);

        CompositeAggregate result = composite(hits);
        if (result == null) {
            return new BucketPage(List.of(), null);
        }
        List<Bucket> buckets = result.buckets().array().stream().map(SitemapBucketsService::toBucket).toList();
        // A full page may have more behind it; a short page is the last one.
        String next = buckets.size() < pageSize || result.afterKey() == null || result.afterKey().isEmpty()
                ? null : encode(result.afterKey());
        return new BucketPage(buckets, next);
    }

    private static CompositeAggregate composite(SearchHits<PropertyDocument> hits) {
        if (!hits.hasAggregations() || !(hits.getAggregations() instanceof ElasticsearchAggregations container)) {
            return null;
        }
        ElasticsearchAggregation aggregation = container.get(AGGREGATION);
        if (aggregation == null || !aggregation.aggregation().getAggregate().isComposite()) {
            return null;
        }
        return aggregation.aggregation().getAggregate().composite();
    }

    private static Bucket toBucket(CompositeBucket bucket) {
        Map<String, FieldValue> key = bucket.key();
        Aggregate min = bucket.aggregations().get("minPrice");
        Aggregate max = bucket.aggregations().get("lastModified");
        Aggregate urlSlug = bucket.aggregations().get("localityUrlSlug");

        String localitySlug = string(key.get("localitySlug"));
        String localityUrlSlug = null;
        if (localitySlug != null && urlSlug != null && urlSlug.isSterms()
                && !urlSlug.sterms().buckets().array().isEmpty()) {
            localityUrlSlug = urlSlug.sterms().buckets().array().get(0).key().stringValue();
        }
        Double minPrice = min == null || !min.isMin() ? null : min.min().value();
        Double latest = max == null || !max.isMax() ? null : max.max().value();
        FieldValue bedrooms = key.get("bedrooms");

        return new Bucket(
                string(key.get("listingType")),
                string(key.get("propertyType")),
                bedrooms == null || bedrooms.isNull() ? null : (int) bedrooms.longValue(),
                string(key.get("sellerType")),
                string(key.get("citySlug")),
                localitySlug,
                localitySlug == null ? null : localityUrlSlug,
                bucket.docCount(),
                minPrice == null || !Double.isFinite(minPrice) ? null
                        : PropertySummaryMapper.plain(BigDecimal.valueOf(minPrice)),
                latest == null || !Double.isFinite(latest) ? null : Instant.ofEpochMilli(latest.longValue()));
    }

    private static String string(FieldValue value) {
        if (value == null || value.isNull()) {
            return null;
        }
        return value.isString() ? value.stringValue() : String.valueOf(value._get());
    }

    // -- cursor ------------------------------------------------------------------

    static String encode(Map<String, FieldValue> afterKey) {
        ObjectNode node = JSON.createObjectNode();
        afterKey.forEach((name, value) -> {
            if (value == null || value.isNull()) {
                node.putNull(name);
            } else if (value.isLong()) {
                node.put(name, value.longValue());
            } else if (value.isDouble()) {
                node.put(name, value.doubleValue());
            } else if (value.isBoolean()) {
                node.put(name, value.booleanValue());
            } else {
                node.put(name, value.stringValue());
            }
        });
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(node.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** @return null for the first page; 400 invalid_parameter for anything this service did not issue */
    static Map<String, FieldValue> decode(String after) {
        if (after == null || after.isBlank()) {
            return null;
        }
        try {
            if (after.length() > 2_000) {
                throw new IllegalArgumentException("too long");
            }
            JsonNode node = JSON.readTree(new String(Base64.getUrlDecoder().decode(after), StandardCharsets.UTF_8));
            if (!node.isObject()) {
                throw new IllegalArgumentException("not an object");
            }
            Map<String, FieldValue> key = new LinkedHashMap<>();
            for (String name : KEYS) {
                JsonNode value = node.get(name);
                if (value == null) {
                    throw new IllegalArgumentException("missing " + name);
                }
                if (value.isNull()) {
                    key.put(name, FieldValue.NULL);
                } else if (value.isIntegralNumber()) {
                    key.put(name, FieldValue.of(value.asLong()));
                } else if (value.isString()) {
                    key.put(name, FieldValue.of(value.asString()));
                } else {
                    throw new IllegalArgumentException("unexpected " + name);
                }
            }
            if (node.size() != KEYS.size()) {
                throw new IllegalArgumentException("unexpected keys");
            }
            return key;
        } catch (RuntimeException e) {
            throw SearchApiException.invalidParameter("after", "after is not a cursor from this feed");
        }
    }

    // -- shapes ------------------------------------------------------------------

    public record BucketPage(List<Bucket> buckets, String after) {
    }

    /**
     * One combination. {@code localitySlug} null means listings with no
     * locality. {@code sellerType} is null only for listings indexed before
     * listing-service sent it (gone after the post-backfill rebuild).
     */
    public record Bucket(String listingType, String propertyType, Integer bedrooms, String sellerType,
            String citySlug, String localitySlug, String localityUrlSlug, long count, BigDecimal minPrice,
            Instant lastModified) {
    }
}
