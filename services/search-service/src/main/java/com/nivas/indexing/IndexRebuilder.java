package com.nivas.indexing;

import java.time.Clock;
import java.time.format.DateTimeFormatter;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.IndexOperations;
import org.springframework.data.elasticsearch.core.index.AliasAction;
import org.springframework.data.elasticsearch.core.index.AliasActionParameters;
import org.springframework.data.elasticsearch.core.index.AliasActions;
import org.springframework.data.elasticsearch.core.mapping.IndexCoordinates;
import org.springframework.stereotype.Service;

import com.nivas.client.ServiceClients;
import com.nivas.common.exception.ConflictException;
import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.search.document.PropertyDocument;

/**
 * Builds a fresh index from listing-service and swaps it in behind the alias.
 *
 * <p>Readers and writers only ever use the alias {@code properties}; the real
 * indices are {@code properties_<timestamp>}. A rebuild therefore never empties
 * the live index — search keeps serving the old one until the new one is
 * complete, and the swap is a single atomic alias update. This is also how a
 * non-additive mapping change ships: deploy, rebuild, done.
 *
 * <p>The source is listing-service's internal snapshot walk (keyset pages of
 * the same {@link ListingSnapshot} the events carry), so a rebuild and the
 * event stream can never disagree about how a listing maps.
 */
@Service
public class IndexRebuilder {

    private static final Logger log = LoggerFactory.getLogger(IndexRebuilder.class);
    private static final int PAGE = 500;
    private static final DateTimeFormatter SUFFIX = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")
            .withZone(ZoneOffset.UTC);

    private final ElasticsearchOperations operations;
    private final PropertyIndexService indexService;
    private final RebuildState state;
    private final ServiceClients clients;
    private final Clock clock;

    public IndexRebuilder(ElasticsearchOperations operations, PropertyIndexService indexService,
            RebuildState state, ServiceClients clients, Clock clock) {
        this.operations = operations;
        this.indexService = indexService;
        this.state = state;
        this.clients = clients;
        this.clock = clock;
    }

    /** Creates a new concrete index with the current settings and mapping. */
    String createIndex() {
        String name = PropertyDocument.INDEX_NAME + "_" + SUFFIX.format(clock.instant());
        IndexOperations template = operations.indexOps(PropertyDocument.class);
        operations.indexOps(IndexCoordinates.of(name)).create(template.createSettings(), template.createMapping());
        return name;
    }

    /**
     * Synchronous: an operator action whose caller should see the count or the
     * failure directly.
     */
    public Result rebuild() {
        String target = createIndex();
        if (!state.begin(target)) {
            operations.indexOps(IndexCoordinates.of(target)).delete();
            throw new ConflictException("A rebuild is already running");
        }
        long total = 0;
        try {
            UUID after = null;
            do {
                Page page = fetch(after);
                total += indexService.bulkIndex(page.items(), IndexCoordinates.of(target));
                after = page.next();
            } while (after != null);

            operations.indexOps(IndexCoordinates.of(target)).refresh();
            Set<String> previous = swapAlias(target);
            // Only after the swap: until then live writes must keep reaching both.
            state.end();
            previous.forEach(old -> operations.indexOps(IndexCoordinates.of(old)).delete());
            log.info("Rebuilt search index {} with {} listings; retired {}", target, total, previous);
            return new Result(target, total);
        } catch (RuntimeException e) {
            state.end();
            try {
                operations.indexOps(IndexCoordinates.of(target)).delete();
            } catch (RuntimeException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
    }

    private Page fetch(UUID after) {
        return clients.call("listing", () -> clients.forService("listing").get()
                .uri(b -> {
                    b.path("/internal/listings/snapshots").queryParam("limit", PAGE)
                            .queryParam("searchableOnly", true);
                    if (after != null) {
                        b.queryParam("after", after);
                    }
                    return b.build();
                })
                .retrieve()
                .body(Page.class));
    }

    /**
     * Points the alias at {@code target} in one atomic request.
     *
     * <p>Handles the upgrade from the monolith, where {@code properties} was a
     * concrete index rather than an alias: an alias cannot share a name with an
     * index, so that index is removed in the same atomic request.
     *
     * @return the indices that held the alias before
     */
    Set<String> swapAlias(String target) {
        String alias = PropertyDocument.INDEX_NAME;
        IndexOperations aliasOps = operations.indexOps(IndexCoordinates.of(alias));
        Set<String> previous = aliasOps.exists()
                ? aliasOps.getAliases(alias).keySet()
                : Set.of();

        boolean concreteIndex = previous.contains(alias);
        AliasActions actions = new AliasActions();
        if (concreteIndex) {
            actions.add(new AliasAction.RemoveIndex(AliasActionParameters.builder().withIndices(alias).build()));
        } else if (!previous.isEmpty()) {
            actions.add(new AliasAction.Remove(AliasActionParameters.builder()
                    .withIndices(previous.toArray(String[]::new)).withAliases(alias).build()));
        }
        actions.add(new AliasAction.Add(AliasActionParameters.builder()
                .withIndices(target).withAliases(alias).withIsWriteIndex(true).build()));
        operations.indexOps(IndexCoordinates.of(target)).alias(actions);

        return concreteIndex ? Set.of() : previous;
    }

    record Page(List<ListingSnapshot> items, UUID next) {

        Page {
            items = items == null ? List.of() : items;
        }
    }

    public record Result(String index, long indexed) {
    }
}
