package com.nivas.client;

import java.time.Duration;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Where the other services are and how this one proves who it is to them.
 *
 * <pre>
 * nivas:
 *   client:
 *     id: lead-service
 *     secret: ${NIVAS_CLIENT_SECRET}
 *     token-uri: http://identity-service:8081/oauth2/token
 *   services:
 *     listing: http://listing-service:8082
 * </pre>
 *
 * <p>Addresses are plain URLs resolved by DNS (compose service names, Kubernetes
 * services). There is no discovery server: the platform already provides one.
 */
@ConfigurationProperties(prefix = "nivas")
public record ServiceClientProperties(
        Client client,
        @DefaultValue Map<String, String> services,
        @DefaultValue Timeouts http) {

    public record Client(String id, String secret, String tokenUri) {
    }

    /**
     * Deliberately short. A slow dependency must fail fast and trip the breaker,
     * not hold a request thread for the platform default of "forever".
     */
    public record Timeouts(
            @DefaultValue("1s") Duration connectTimeout,
            @DefaultValue("3s") Duration readTimeout) {
    }

    public String serviceUrl(String name) {
        String url = services.get(name);
        if (url == null || url.isBlank()) {
            throw new IllegalStateException("No URL configured for service '" + name
                    + "'; set nivas.services." + name);
        }
        return url;
    }
}
