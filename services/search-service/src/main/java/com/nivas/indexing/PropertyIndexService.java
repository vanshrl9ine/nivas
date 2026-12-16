package com.nivas.indexing;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.elasticsearch.client.elc.NativeQuery;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.mapping.IndexCoordinates;
import org.springframework.data.elasticsearch.core.query.IndexQuery;
import org.springframework.data.elasticsearch.core.query.IndexQueryBuilder;
import org.springframework.stereotype.Service;

import co.elastic.clients.elasticsearch._types.query_dsl.Query;

import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.search.document.PropertyDocument;

/**
 * Owns every write to the search index.
 *
 * <p><b>Tombstones instead of deletes.</b> A listing that stops being searchable
 * is overwritten with its non-ACTIVE status (and no type-ahead entries) rather
 * than deleted. A delete leaves nothing to compare versions against once
 * Elasticsearch forgets the delete (60 seconds by default), so a late, stale
 * ACTIVE snapshot — a retry, a replay, a rebuild racing the stream — would
 * resurrect an archived listing. A tombstone keeps the version, so the stale
 * write is rejected forever. Every read path already filters on
 * {@code status = ACTIVE}; {@link #purgeTombstones} reclaims the space later.
 *
 * <p><b>Rebuild-aware writes.</b> While {@link IndexRebuilder} fills a fresh
 * index, live snapshots are written to both the live alias and the new index,
 * so nothing that changes mid-rebuild is lost at the swap.
 */
@Service
public class PropertyIndexService {

    private static final Logger log = LoggerFactory.getLogger(PropertyIndexService.class);

    private final ElasticsearchOperations operations;
    private final PropertyDocumentMapper mapper;
    private final RebuildState rebuildState;

    public PropertyIndexService(ElasticsearchOperations operations, PropertyDocumentMapper mapper,
            RebuildState rebuildState) {
        this.operations = operations;
        this.mapper = mapper;
        this.rebuildState = rebuildState;
    }

    /** Brings the index in line with one snapshot, whatever its status. */
    public void apply(ListingSnapshot snapshot) {
        PropertyDocument document = toDocument(snapshot);
        write(document, IndexCoordinates.of(PropertyDocument.INDEX_NAME));
        rebuildState.buildingIndex().ifPresent(target -> write(document, IndexCoordinates.of(target)));
    }

    PropertyDocument toDocument(ListingSnapshot snapshot) {
        PropertyDocument document = mapper.toDocument(snapshot);
        if (!snapshot.searchable()) {
            // A completion suggester cannot filter by status, so a tombstone must
            // carry no suggestions or an archived listing keeps appearing in the
            // type-ahead.
            document.setSuggest(null);
        }
        return document;
    }

    private void write(PropertyDocument document, IndexCoordinates index) {
        try {
            operations.save(document, index);
            log.debug("Indexed listing {} v{} ({}) into {}", document.getId(), document.getVersion(),
                    document.getStatus(), index.getIndexName());
        } catch (RuntimeException ex) {
            // The index already holds a newer revision: the version guard doing
            // its job. Retrying would never converge, so this is success.
            if (isVersionConflict(ex)) {
                log.debug("Skipped listing {}: {} already holds a newer version", document.getId(),
                        index.getIndexName());
                return;
            }
            throw ex;
        }
    }

    /** Bulk write used by the rebuild. Version conflicts in a bulk are reported per item and ignored. */
    int bulkIndex(List<ListingSnapshot> snapshots, IndexCoordinates index) {
        List<IndexQuery> queries = snapshots.stream()
                .map(this::toDocument)
                .map(document -> new IndexQueryBuilder()
                        .withId(document.getId())
                        .withObject(document)
                        .withVersion(document.getVersion())
                        .build())
                .toList();
        if (queries.isEmpty()) {
            return 0;
        }
        try {
            operations.bulkIndex(queries, index);
        } catch (RuntimeException ex) {
            // A live write that got there first with a newer version shows up as
            // a per-item conflict; the newer document is the one we want.
            if (!isVersionConflict(ex)) {
                throw ex;
            }
            log.debug("Bulk write into {} skipped some stale documents", index.getIndexName());
        }
        return queries.size();
    }

    /**
     * Deletes tombstones old enough that no stale write for them can still be in
     * flight. Runs from {@link IndexMaintenance}.
     *
     * @return how many documents were removed
     */
    public long purgeTombstones(Duration olderThan) {
        Instant cutoff = Instant.now().minus(olderThan);
        Query query = Query.of(q -> q.bool(b -> b
                .mustNot(m -> m.term(t -> t.field("status").value(PropertyStatus.ACTIVE.name())))
                .filter(f -> f.range(r -> r.date(d -> d.field("updatedAt").lt(cutoff.toString()))))));
        var response = operations.delete(
                org.springframework.data.elasticsearch.core.query.DeleteQuery.builder(
                        NativeQuery.builder().withQuery(query).build()).build(),
                PropertyDocument.class);
        return response.getDeleted();
    }

    static boolean isVersionConflict(RuntimeException ex) {
        return containsAny(ex, "version_conflict", "version conflict", "409");
    }

    static boolean isNotFound(RuntimeException ex) {
        return containsAny(ex, "index_not_found", "404", "not_found");
    }

    private static boolean containsAny(Throwable throwable, String... needles) {
        for (Throwable current = throwable; current != null; current = current.getCause()) {
            String message = current.getMessage();
            if (message == null) {
                continue;
            }
            String lower = message.toLowerCase();
            for (String needle : needles) {
                if (lower.contains(needle)) {
                    return true;
                }
            }
        }
        return false;
    }
}
