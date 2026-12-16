package com.nivas.catalog.lifecycle;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Runs {@link ListingExpiryRun} on a schedule; off in tests, which run it on demand. */
@Component
@ConditionalOnProperty(prefix = "nivas.listing", name = "expiry-enabled", matchIfMissing = true)
public class ListingExpiryJob {

    private final ListingExpiryRun pass;

    public ListingExpiryJob(ListingExpiryRun pass) {
        this.pass = pass;
    }

    @Scheduled(fixedDelayString = "${nivas.listing.expiry-interval:PT10M}", initialDelayString = "PT1M")
    public void run() {
        pass.run();
    }
}
