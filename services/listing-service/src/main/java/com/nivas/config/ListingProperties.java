package com.nivas.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Listing lifecycle knobs.
 *
 * @param activePeriod     how long a listing stays live after publish or refresh
 * @param refreshCooldown  minimum gap between refreshes; refresh counts as
 *                         "fresh" for ranking, so it must not be spammable
 * @param expiryBatchSize  listings expired per transaction by the expiry job
 */
@ConfigurationProperties(prefix = "nivas.listing")
public record ListingProperties(Duration activePeriod, Duration refreshCooldown, Integer expiryBatchSize) {

    public ListingProperties {
        activePeriod = activePeriod == null ? Duration.ofDays(60) : activePeriod;
        refreshCooldown = refreshCooldown == null ? Duration.ofHours(24) : refreshCooldown;
        expiryBatchSize = expiryBatchSize == null ? 200 : expiryBatchSize;
    }
}
