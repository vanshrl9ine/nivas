package com.nivas.seller;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import com.nivas.client.ServiceTokenProvider;
import com.nivas.contracts.events.EntitlementChanged;

/**
 * Asks monetization-service for a seller's plan right now (W3-QA1-BE1-3).
 *
 * <p>Only {@link ListingQuota} calls this, and only when it is about to refuse
 * a publish: the seller may have paid a moment ago. It runs inside the
 * publishing transaction, so it has a short time budget and uses only a service
 * token already at hand. Without an answer the replica's refusal stands.
 */
@Component
public class EntitlementClient {

    private static final Logger log = LoggerFactory.getLogger(EntitlementClient.class);

    private final ObjectProvider<ServiceTokenProvider> tokens;
    private final RestClient monetization;

    public EntitlementClient(ObjectProvider<ServiceTokenProvider> tokens, RestClient.Builder builder,
            @Value("${nivas.services.monetization:http://localhost:8086}") String monetizationUrl,
            @Value("${nivas.listing.entitlement-check-timeout:PT0.5S}") Duration timeout) {
        this.tokens = tokens;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(timeout);
        factory.setReadTimeout(timeout);
        this.monetization = builder.clone().baseUrl(monetizationUrl).requestFactory(factory).build();
    }

    /** The seller's plan now, or empty when monetization did not say in time. */
    Optional<EntitlementChanged> current(UUID sellerId) {
        ServiceTokenProvider provider = tokens.getIfAvailable();
        if (provider == null) {
            return Optional.empty();
        }
        try {
            Optional<String> token = provider.tokenIfReady();
            if (token.isEmpty()) {
                log.info("No service token at hand; the seller's plan is as the replica has it");
                return Optional.empty();
            }
            return Optional.ofNullable(monetization.get()
                    .uri("/internal/entitlements/{userId}", sellerId)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token.get())
                    .retrieve()
                    .body(EntitlementChanged.class));
        } catch (RuntimeException e) {
            log.warn("Monetization did not confirm the seller's plan; the replica's answer stands: {}", e.toString());
            return Optional.empty();
        }
    }
}
