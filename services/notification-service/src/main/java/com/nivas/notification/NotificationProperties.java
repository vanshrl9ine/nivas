package com.nivas.notification;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param logOtpCodes         print OTP codes unmasked in delivery logs; local
 *                            development only
 * @param maxAttempts         attempts per delivery before it is left FAILED
 * @param retryInitialBackoff wait before the first retry; doubles each attempt
 * @param retryMaxBackoff     ceiling for that doubling
 * @param retryInterval       how often the retry job looks for due deliveries
 * @param retryBatchSize      deliveries per retry run, so one run stays short
 */
@ConfigurationProperties(prefix = "nivas.notification")
public record NotificationProperties(
        @DefaultValue("false") boolean logOtpCodes,
        @DefaultValue("5") int maxAttempts,
        @DefaultValue("30s") Duration retryInitialBackoff,
        @DefaultValue("30m") Duration retryMaxBackoff,
        @DefaultValue("15s") Duration retryInterval,
        @DefaultValue("50") int retryBatchSize) {

    /**
     * Wait after the given number of failed attempts: initial, then doubling,
     * capped. Exponential so a provider outage is not hammered, capped so a
     * message is not deferred for a day once the provider is back.
     */
    public Duration backoffAfter(int failedAttempts) {
        int exponent = Math.max(0, Math.min(failedAttempts - 1, 20));
        Duration delay = retryInitialBackoff.multipliedBy(1L << exponent);
        return delay.compareTo(retryMaxBackoff) > 0 ? retryMaxBackoff : delay;
    }
}
