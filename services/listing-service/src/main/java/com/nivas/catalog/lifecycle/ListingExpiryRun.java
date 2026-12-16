package com.nivas.catalog.lifecycle;

import java.time.Clock;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;

import com.nivas.catalog.PropertyRepository;
import com.nivas.catalog.PropertyService;
import com.nivas.config.ListingProperties;

/**
 * One pass of the listing lifecycle: moves listings past their expiry to
 * EXPIRED, telling each seller (see {@link ListingExpiryNotices}), then reminds
 * sellers whose listings expire in the next three days.
 *
 * <p>Each listing goes through {@link PropertyService#expire} in its own
 * transaction, which re-checks the expiry under the row's optimistic lock. A
 * seller who refreshes between the scan and the update therefore wins, and one
 * bad row cannot block the rest. Running on several replicas at once is safe
 * for the same reason; the only cost is a wasted read.
 *
 * <p>Run on a schedule by {@link ListingExpiryJob} and on demand, outside
 * production, by the admin trigger (T-27).
 */
@Component
public class ListingExpiryRun {

    private static final Logger log = LoggerFactory.getLogger(ListingExpiryRun.class);

    /** What one pass did. */
    public record Result(int expired, int reminded) {
    }

    private final PropertyRepository properties;
    private final PropertyService service;
    private final ListingProperties settings;
    private final ListingExpiryNotices notices;
    private final Clock clock;

    public ListingExpiryRun(PropertyRepository properties, PropertyService service, ListingProperties settings,
            ListingExpiryNotices notices, Clock clock) {
        this.properties = properties;
        this.service = service;
        this.settings = settings;
        this.notices = notices;
        this.clock = clock;
    }

    public Result run() {
        List<UUID> due = properties.findExpiredIds(clock.instant(), PageRequest.of(0, settings.expiryBatchSize()));
        int expired = 0;
        for (UUID id : due) {
            try {
                if (service.expire(id)) {
                    expired++;
                }
            } catch (RuntimeException e) {
                log.warn("Could not expire listing {}: {}", id, e.toString());
            }
        }
        if (expired > 0) {
            log.info("Expired {} listing(s)", expired);
        }
        // Then the reminders for what expires next; each is sent once per expiry.
        return new Result(expired, notices.remindExpiring());
    }
}
