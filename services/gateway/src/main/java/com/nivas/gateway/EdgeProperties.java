package com.nivas.gateway;

import java.time.Duration;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param permitsPerWindow        requests one client IP may make per window across
 *                                the whole API; coarse flood protection only —
 *                                services keep their own per-endpoint limits
 * @param window                  the fixed window length
 * @param blockedPrefixes         paths that exist on services but must never be
 *                                reachable from outside (service-to-service and
 *                                management endpoints)
 * @param allowedOrigins          browser origins allowed by CORS
 * @param trustedKey              the shared secret the website's server sends in
 *                                {@code X-Nivas-Edge-Key} ({@code NIVAS_EDGE_TRUSTED_KEY});
 *                                blank turns the trusted lane off
 * @param trustedPermitsPerWindow requests per window for all trusted
 *                                (server-side rendering) calls together: one
 *                                shared bucket, not one per IP
 * @param clickPermitsPerClient   edge-only clicks ({@link EdgeFilter#EDGE_ONLY_WRITES})
 *                                per visitor per window, keyed on the visitor address
 *                                the website's server forwards
 * @param clickPermitsGlobal      edge-only clicks per window for all visitors whose
 *                                address was not forwarded, together: a conservative
 *                                cap, so a leaked key cannot flood the route
 */
@ConfigurationProperties(prefix = "nivas.edge")
public record EdgeProperties(Integer permitsPerWindow, Duration window, List<String> blockedPrefixes,
        List<String> allowedOrigins, String trustedKey, Integer trustedPermitsPerWindow,
        Integer clickPermitsPerClient, Integer clickPermitsGlobal) {

    public EdgeProperties {
        permitsPerWindow = permitsPerWindow == null ? 600 : permitsPerWindow;
        window = window == null ? Duration.ofMinutes(1) : window;
        blockedPrefixes = blockedPrefixes == null ? List.of("/internal", "/oauth2", "/actuator")
                : List.copyOf(blockedPrefixes);
        allowedOrigins = allowedOrigins == null ? List.of("http://localhost:3000", "http://localhost:5173")
                : List.copyOf(allowedOrigins);
        trustedKey = trustedKey == null || trustedKey.isBlank() ? null : trustedKey.trim();
        trustedPermitsPerWindow = trustedPermitsPerWindow == null ? 30_000 : trustedPermitsPerWindow;
        clickPermitsPerClient = clickPermitsPerClient == null ? 30 : clickPermitsPerClient;
        clickPermitsGlobal = clickPermitsGlobal == null ? 300 : clickPermitsGlobal;
    }

    /** Whether a trusted key is configured; without one every request is untrusted. */
    public boolean trustedLaneEnabled() {
        return trustedKey != null;
    }

    /** Never print the key, not even in a debugger's toString. */
    @Override
    public String toString() {
        return "EdgeProperties[permitsPerWindow=" + permitsPerWindow + ", window=" + window + ", blockedPrefixes="
                + blockedPrefixes + ", allowedOrigins=" + allowedOrigins + ", trustedKey="
                + (trustedKey == null ? "unset" : "set") + ", trustedPermitsPerWindow=" + trustedPermitsPerWindow
                + ", clickPermitsPerClient=" + clickPermitsPerClient + ", clickPermitsGlobal=" + clickPermitsGlobal
                + "]";
    }
}
