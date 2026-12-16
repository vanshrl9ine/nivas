package com.nivas.catalog.snapshot;

import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.nivas.catalog.PropertyRepository;
import com.nivas.catalog.domain.Property;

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
 */
@Service
public class SnapshotRepublisher {

    static final int BATCH = 200;

    private static final Logger log = LoggerFactory.getLogger(SnapshotRepublisher.class);

    private final JdbcTemplate jdbc;
    private final PropertyRepository properties;
    private final ListingSnapshots snapshots;
    private final TransactionTemplate transactions;

    public SnapshotRepublisher(JdbcTemplate jdbc, PropertyRepository properties, ListingSnapshots snapshots,
            TransactionTemplate transactions) {
        this.jdbc = jdbc;
        this.properties = properties;
        this.snapshots = snapshots;
        this.transactions = transactions;
    }

    /** @return how many listings were republished */
    public long republishAll() {
        long total = 0;
        // Postgres orders uuids as unsigned bytes; the nil uuid is below every id.
        UUID after = new UUID(0, 0);
        while (true) {
            UUID from = after;
            List<UUID> ids = transactions.execute(status -> batch(from));
            if (ids == null || ids.isEmpty()) {
                break;
            }
            total += ids.size();
            after = ids.getLast();
        }
        log.info("Republished the snapshots of {} listings", total);
        return total;
    }

    private List<UUID> batch(UUID after) {
        List<UUID> ids = jdbc.queryForList("SELECT id FROM properties WHERE id > ? ORDER BY id LIMIT ?", UUID.class,
                after, BATCH);
        if (ids.isEmpty()) {
            return ids;
        }
        jdbc.update("UPDATE properties SET version = version + 1 WHERE id = ANY (?)",
                (Object) ids.toArray(UUID[]::new));
        for (Property property : properties.findAllById(ids)) {
            snapshots.publish(property);
        }
        return ids;
    }
}
