package com.nivas.cache;

import java.time.Duration;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Per-cache TTLs, by cache name.
 *
 * <pre>
 * nivas:
 *   cache:
 *     default-ttl: 60s
 *     ttls:
 *       property-detail: 10m
 * </pre>
 *
 * A single global TTL would force the same expiry on reference data (safe for
 * hours) and on search results (stale within seconds), so each service names
 * its own.
 */
@ConfigurationProperties(prefix = "nivas.cache")
public record NivasCacheProperties(Duration defaultTtl, Map<String, Duration> ttls) {

    public NivasCacheProperties {
        defaultTtl = defaultTtl == null ? Duration.ofSeconds(60) : defaultTtl;
        ttls = ttls == null ? Map.of() : Map.copyOf(ttls);
    }
}
