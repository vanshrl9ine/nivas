package com.nivas.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Server-side GA4 Measurement Protocol (BE2-26, F-36): {@code
 * NIVAS_GA_MP_ENABLED}, {@code NIVAS_GA_MEASUREMENT_ID}, {@code
 * NIVAS_GA_API_SECRET}, {@code NIVAS_GA_MP_BASE_URL}. Off by default. The API
 * secret is a credential: it is never logged, and {@link #toString()} leaves
 * it out.
 *
 * @param pollInterval how often unsent purchases are posted
 * @param maxAttempts  after this many failed posts a purchase is given up
 */
@ConfigurationProperties(prefix = "nivas.analytics.ga-mp")
public record GaMeasurementProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("") String measurementId,
        @DefaultValue("") String apiSecret,
        @DefaultValue("https://www.google-analytics.com") String baseUrl,
        @DefaultValue("PT10S") Duration pollInterval,
        @DefaultValue("5") int maxAttempts) {

    /** On, and with both the measurement id and the secret it needs. */
    public boolean usable() {
        return enabled && !measurementId.isBlank() && !apiSecret.isBlank();
    }

    @Override
    public String toString() {
        return "GaMeasurementProperties[enabled=" + enabled + ", measurementId=" + measurementId + ", baseUrl="
                + baseUrl + ", apiSecret=" + (apiSecret.isBlank() ? "<empty>" : "<set>") + "]";
    }
}
