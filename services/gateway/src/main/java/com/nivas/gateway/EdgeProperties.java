package com.nivas.gateway;

import java.time.Duration;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param permitsPerWindow requests one client IP may make per window across the
 *                         whole API; coarse flood protection only — services
 *                         keep their own per-endpoint limits
 * @param window           the fixed window length
 * @param blockedPrefixes  paths that exist on services but must never be
 *                         reachable from outside (service-to-service and
 *                         management endpoints)
 */
@ConfigurationProperties(prefix = "nivas.edge")
public record EdgeProperties(Integer permitsPerWindow, Duration window, List<String> blockedPrefixes,
        List<String> allowedOrigins) {

    public EdgeProperties {
        permitsPerWindow = permitsPerWindow == null ? 600 : permitsPerWindow;
        window = window == null ? Duration.ofMinutes(1) : window;
        blockedPrefixes = blockedPrefixes == null ? List.of("/internal", "/oauth2", "/actuator")
                : List.copyOf(blockedPrefixes);
        allowedOrigins = allowedOrigins == null ? List.of("http://localhost:3000", "http://localhost:5173")
                : List.copyOf(allowedOrigins);
    }
}
