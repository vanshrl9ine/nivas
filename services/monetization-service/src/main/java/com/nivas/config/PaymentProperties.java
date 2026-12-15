package com.nivas.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** Payment provider settings, carried over from the monolith's {@code nivas.payments}. */
@Validated
@ConfigurationProperties(prefix = "nivas.payments")
public record PaymentProperties(
        /** Which gateway bean is active: {@code mock} or a real provider. */
        @NotBlank String gateway,

        /**
         * HMAC secret the provider signs webhook bodies with. Without a
         * correct one the webhook endpoint would be an unauthenticated
         * "grant me a package" API, so it is validated for length rather
         * than merely being present.
         */
        @NotBlank @Size(min = 16, message = "Webhook secret must be at least 16 characters")
        String webhookSecret,

        /** Provider API key id. Unused by the mock gateway. */
        String keyId,

        /** Provider API secret. Never logged, never returned by any endpoint. */
        String keySecret,

        /** How long an unpaid order holds its coupon redemption before being swept. */
        @NotNull @DefaultValue("30m") Duration orderTtl) {
}
