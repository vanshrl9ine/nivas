package com.nivas.moderation.checks;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import com.nivas.client.ServiceTokenProvider;

/**
 * The locality median from search-service (BE2-23, DEC-83 c) for the price
 * outlier check. Best effort by design (§3.12): 300 ms at most, and on any
 * failure, or with no client credentials configured, the check is skipped
 * rather than holding up a seller's publish. The service token is taken only if
 * one is at hand ({@link ServiceTokenProvider#tokenIfReady()}): the call never
 * waits on identity-service, and the check is skipped while a token is fetched
 * in the background.
 */
@Component
public class PriceStats {

    private static final Logger log = LoggerFactory.getLogger(PriceStats.class);

    /** {@code GET /internal/search/price-stats}: nulls when count is 0. */
    public record Stats(long count, BigDecimal median, BigDecimal p10, BigDecimal p90) {
    }

    /** One comparable set: the same filters as {@code /api/v1/search}. */
    public record Query(String citySlug, String localitySlug, String listingType, String propertyType,
            Short bedrooms) {
    }

    private final RestClient client;
    private final ObjectProvider<ServiceTokenProvider> tokens;

    public PriceStats(RestClient.Builder builder, ObjectProvider<ServiceTokenProvider> tokens,
            @Value("${nivas.services.search:http://localhost:8083}") String searchUrl,
            @Value("${nivas.listing.price-stats-timeout:PT0.3S}") Duration timeout) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(timeout);
        factory.setReadTimeout(timeout);
        this.client = builder.clone().baseUrl(searchUrl).requestFactory(factory).build();
        this.tokens = tokens;
    }

    /** Starts fetching the service token, so the first check after start-up usually has one. */
    @EventListener(ApplicationReadyEvent.class)
    void warmToken() {
        ServiceTokenProvider provider = tokens.getIfAvailable();
        if (provider != null) {
            try {
                provider.tokenIfReady();
            } catch (RuntimeException e) {
                log.warn("Service token not available yet: {}", e.toString());
            }
        }
    }

    public Optional<Stats> lookup(Query query) {
        ServiceTokenProvider provider = tokens.getIfAvailable();
        if (provider == null) {
            return Optional.empty();
        }
        try {
            Optional<String> token = provider.tokenIfReady();
            if (token.isEmpty()) {
                log.info("No service token at hand yet; the price outlier check is skipped");
                return Optional.empty();
            }
            Stats stats = client.get()
                    .uri(uri -> uri.path("/internal/search/price-stats")
                            .queryParam("citySlug", query.citySlug())
                            .queryParam("localitySlug", query.localitySlug())
                            .queryParam("listingType", query.listingType())
                            .queryParam("propertyType", query.propertyType())
                            .queryParam("bedrooms", query.bedrooms())
                            .build())
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token.get())
                    .retrieve()
                    .body(Stats.class);
            return Optional.ofNullable(stats);
        } catch (RuntimeException e) {
            log.warn("Price stats unavailable; the outlier check is skipped: {}", e.toString());
            return Optional.empty();
        }
    }
}
