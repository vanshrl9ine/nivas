package com.nivas.catalog.snapshot;

import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.nivas.catalog.PropertyRepository;
import com.nivas.catalog.domain.Property;
import com.nivas.config.CacheNames;

/**
 * Re-emits the current snapshot of every listing through the outbox (B1-W1-4).
 *
 * <p>For changes made in SQL that emit no event: the V7_1 ref and city
 * backfill and the V8 badge reset. Every replica (search, monetization,
 * analytics, lead) then catches up from its normal consumer. Each listing's
 * version is bumped by one, because replicas ignore a snapshot whose version is
 * not newer than the one they hold; {@code updated_at} is left alone, so
 * nothing looks edited. Runs in batches of {@value #BATCH}, one transaction
 * each, in id order, so a retry after a failure only repeats the work (each
 * repeat is just one more harmless version).
 *
 * <p>It also re-checks stored photo links on the way: a pasted link saved
 * before links lost their query keeps its photo but loses the {@code ?...} and
 * {@code #...} part (wave-2 privacy gate), so the republished snapshot, and every
 * page built from it, no longer carries that seller-chosen text.
 */
@Service
public class SnapshotRepublisher {

    static final int BATCH = 200;

    private static final Logger log = LoggerFactory.getLogger(SnapshotRepublisher.class);

    private final JdbcTemplate jdbc;
    private final PropertyRepository properties;
    private final ListingSnapshots snapshots;
    private final TransactionTemplate transactions;
    private final CacheManager caches;

    public SnapshotRepublisher(JdbcTemplate jdbc, PropertyRepository properties, ListingSnapshots snapshots,
            TransactionTemplate transactions, CacheManager caches) {
        this.jdbc = jdbc;
        this.properties = properties;
        this.snapshots = snapshots;
        this.transactions = transactions;
        this.caches = caches;
    }

    /** @return how many listings were republished */
    public long republishAll() {
        long total = 0;
        long stripped = 0;
        // Postgres orders uuids as unsigned bytes; the nil uuid is below every id.
        UUID after = new UUID(0, 0);
        while (true) {
            UUID from = after;
            Batch done = transactions.execute(status -> batch(from));
            if (done == null || done.ids().isEmpty()) {
                break;
            }
            total += done.ids().size();
            stripped += done.cleaned().size();
            Cache details = caches.getCache(CacheNames.PROPERTY_DETAIL);
            if (details != null) {
                done.cleaned().forEach(details::evict);
            }
            after = done.ids().getLast();
        }
        log.info("Republished the snapshots of {} listings; removed the query from {} photo links", total,
                stripped);
        return total;
    }

    /** @param cleaned listings whose photo links lost a query, once per link */
    private record Batch(List<UUID> ids, List<UUID> cleaned) {
    }

    private Batch batch(UUID after) {
        List<UUID> ids = jdbc.queryForList("SELECT id FROM properties WHERE id > ? ORDER BY id LIMIT ?", UUID.class,
                after, BATCH);
        if (ids.isEmpty()) {
            return new Batch(ids, List.of());
        }
        UUID[] batch = ids.toArray(UUID[]::new);
        List<UUID> cleaned = jdbc.queryForList("""
                UPDATE property_images SET url = substring(url FROM '^[^?#]*')
                WHERE property_id = ANY (?) AND media_id IS NULL AND url ~ '[?#]'
                RETURNING property_id
                """, UUID.class, (Object) batch);
        jdbc.update("UPDATE properties SET version = version + 1 WHERE id = ANY (?)", (Object) batch);
        for (Property property : properties.findAllById(ids)) {
            snapshots.publish(property);
        }
        return new Batch(ids, cleaned);
    }
}
