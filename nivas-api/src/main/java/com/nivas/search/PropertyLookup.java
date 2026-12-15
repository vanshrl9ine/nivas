package com.nivas.search;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.data.elasticsearch.client.elc.NativeQueryBuilder;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.SearchHits;
import org.springframework.stereotype.Component;

import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.search.document.PropertyDocument;
import com.nivas.search.dto.SearchDtos.PropertySummary;

import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;

/**
 * Hydrates listing summaries from a set of ids.
 *
 * <p>Several features hold ids and nothing else — placement slots, a shortlist,
 * recently-viewed, a comparison set — and all of them need the same card-shaped
 * payload. The lookup goes to Elasticsearch rather than Postgres because the
 * summary is exactly the projection the index already stores; fetching it from
 * the write model would mean a join per listing for the locality and cover image.
 *
 * <p><strong>Order is preserved.</strong> Elasticsearch returns a terms query in
 * index order, which is meaningless to a caller holding "most recently viewed
 * first" or "slot 0, then slot 1". Re-sorting here means no caller has to
 * remember to do it, and none of them can forget.
 */
@Component
public class PropertyLookup {

    private final ElasticsearchOperations operations;

    public PropertyLookup(ElasticsearchOperations operations) {
        this.operations = operations;
    }

    /**
     * @return summaries in the order the ids were given, skipping any that are
     *         missing or no longer active — a shortlisted home that has since
     *         been taken down should quietly disappear, not 404 the page
     */
    public List<PropertySummary> byIds(List<UUID> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }

        List<String> wanted = ids.stream().map(UUID::toString).distinct().toList();

        Query query = Query.of(q -> q.bool(b -> b
                .filter(f -> f.terms(t -> t.field("id")
                        .terms(tv -> tv.value(wanted.stream().map(FieldValue::of).toList()))))
                .filter(f -> f.term(t -> t.field("status").value(PropertyStatus.ACTIVE.name())))));

        SearchHits<PropertyDocument> hits = operations.search(
                new NativeQueryBuilder().withQuery(query).withMaxResults(wanted.size()).build(),
                PropertyDocument.class);

        Map<String, PropertySummary> found = new LinkedHashMap<>();
        hits.forEach(hit -> {
            PropertyDocument doc = hit.getContent();
            found.put(doc.getId(), PropertySummaryMapper.toSummary(doc));
        });

        return wanted.stream().map(found::get).filter(java.util.Objects::nonNull).toList();
    }
}
