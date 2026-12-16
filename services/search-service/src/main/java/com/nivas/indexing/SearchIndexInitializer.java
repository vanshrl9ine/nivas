package com.nivas.indexing;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.IndexOperations;
import org.springframework.data.elasticsearch.core.mapping.IndexCoordinates;
import org.springframework.stereotype.Component;

import com.nivas.search.document.PropertyDocument;

/**
 * Makes sure the {@code properties} alias exists, with the right mapping,
 * before anything writes to it.
 *
 * <p>This is not belt-and-braces. If nothing creates the index, the first write
 * makes Elasticsearch auto-create {@code properties} from the shape of that one
 * document: {@code location} as two floats instead of a {@code geo_point},
 * {@code suggest} as an object instead of a completion field, no analyzers, no
 * synonyms. Search still "works", with every relevance feature silently gone.
 *
 * <p>On a fresh cluster it creates {@code properties_<timestamp>} and points the
 * alias at it. On an existing one it pushes additive mapping changes (a new
 * field) into the live index: the mapping is {@code dynamic: strict}, so a
 * document carrying a field the index has never heard of is rejected, and the
 * indexer would dead-letter every listing edit after a release.
 *
 * <p>Runs on {@code ApplicationReadyEvent} and is never fatal: a briefly
 * unreachable Elasticsearch should not stop the service from starting.
 */
@Component
public class SearchIndexInitializer {

    private static final Logger log = LoggerFactory.getLogger(SearchIndexInitializer.class);

    private final ElasticsearchOperations operations;
    private final IndexRebuilder rebuilder;

    public SearchIndexInitializer(ElasticsearchOperations operations, IndexRebuilder rebuilder) {
        this.operations = operations;
        this.rebuilder = rebuilder;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void ensureIndex() {
        IndexOperations live = operations.indexOps(IndexCoordinates.of(PropertyDocument.INDEX_NAME));
        try {
            if (!live.exists()) {
                String created = rebuilder.createIndex();
                rebuilder.swapAlias(created);
                log.info("Created search index {} behind alias '{}'", created, PropertyDocument.INDEX_NAME);
                return;
            }
            live.putMapping(operations.indexOps(PropertyDocument.class).createMapping());
            log.info("Search alias '{}' exists; mapping brought up to date", PropertyDocument.INDEX_NAME);
        } catch (RuntimeException ex) {
            // Loud, because unresolved it degrades search quality invisibly. A
            // rejected mapping update means a non-additive change: rebuild.
            log.error("Could not prepare search index '{}'. Fix Elasticsearch, then "
                    + "POST /api/v1/admin/index/rebuild.", PropertyDocument.INDEX_NAME, ex);
        }
    }
}
