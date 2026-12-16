package com.nivas.indexing;

import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Reclaims tombstones; see {@link PropertyIndexService} for why they exist. */
@Component
public class IndexMaintenance {

    private static final Logger log = LoggerFactory.getLogger(IndexMaintenance.class);

    /**
     * Far longer than any retry backoff or consumer lag we would tolerate, so a
     * stale write for a purged listing is not realistically still in flight.
     */
    static final Duration TOMBSTONE_RETENTION = Duration.ofDays(7);

    private final PropertyIndexService indexService;

    public IndexMaintenance(PropertyIndexService indexService) {
        this.indexService = indexService;
    }

    @Scheduled(cron = "${nivas.search.tombstone-purge-cron:0 17 3 * * *}")
    public void purge() {
        try {
            long removed = indexService.purgeTombstones(TOMBSTONE_RETENTION);
            if (removed > 0) {
                log.info("Purged {} tombstoned listings from the index", removed);
            }
        } catch (RuntimeException e) {
            log.warn("Tombstone purge failed; will retry tomorrow: {}", e.toString());
        }
    }
}
