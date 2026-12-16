package com.nivas.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.NotNull;

/**
 * Razorpay settings ({@code NIVAS_RAZORPAY_*}, tech-design §A5.3). Read only
 * when {@code nivas.payments.gateway=razorpay}; the secrets are never logged
 * and never returned by any endpoint.
 */
@Validated
@ConfigurationProperties(prefix = "nivas.payments.razorpay")
public record RazorpayProperties(
        /** The public key id the checkout widget is opened with. */
        String keyId,
        /** API secret: Basic auth for the API, and the checkout signature key. */
        String keySecret,
        /** What Razorpay signs webhook bodies with (set in its dashboard). */
        String webhookSecret,
        @NotNull @DefaultValue("https://api.razorpay.com") String baseUrl,
        @NotNull @DefaultValue("2s") Duration connectTimeout,
        @NotNull @DefaultValue("10s") Duration readTimeout) {

    /** Without logging any of the values. */
    @Override
    public String toString() {
        return "RazorpayProperties[keyId=" + keyId + ", baseUrl=" + baseUrl + "]";
    }
}
