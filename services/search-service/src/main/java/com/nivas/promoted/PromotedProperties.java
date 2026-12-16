package com.nivas.promoted;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Promoted serving (BE2-15, §3.10).
 *
 * @param monetizationTimeout how long a request waits for live placements
 *                            before it fails open with empty arrays (300 ms)
 * @param placementCacheTtl   how long a surface's live placements are reused
 *                            (the Caffeine {@code placements-live} cache, 30 s);
 *                            the order is never cached
 */
@ConfigurationProperties(prefix = "nivas.promoted")
public record PromotedProperties(
        @DefaultValue("PT0.3S") Duration monetizationTimeout,
        @DefaultValue("PT30S") Duration placementCacheTtl) {
}
