package com.nivas.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.Min;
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

        /**
         * How long an order may stay PENDING ({@code NIVAS_ORDER_PENDING_TTL});
         * fixed on the order at checkout as its {@code expiresAt}. Past it the
         * order is EXPIRED and its coupon use goes back (BE2-19, T-11).
         */
        @NotNull @DefaultValue("30m") Duration orderTtl,

        /**
         * A PENDING order older than this is reconciled with the provider, so a
         * lost webhook still fulfils (tech-design §A5.3).
         */
        @NotNull @DefaultValue("2m") Duration reconcileAfter,

        /**
         * The paid-plans switch ({@code NIVAS_PAID_PLANS_ENABLED}, DEC-04). Off
         * by default: until a real gateway has passed UAT, checkout of any
         * priced package answers 409 {@code paid_plans_disabled}. The free
         * plan is unaffected. Local compose, the demo stack and the ITs turn
         * it on with the mock gateway; the production guard refuses it on
         * with the mock anywhere but local and test.
         */
        @DefaultValue("false") boolean paidPlansEnabled,

        /**
         * Largest webhook body taken in (BE2-08); a larger one is 413 and is
         * neither read further nor stored. Provider events are a few KB.
         */
        @Min(1024) @DefaultValue("65536") int webhookMaxBytes,

        /**
         * Deliveries with a bad signature one address may send per minute before
         * further deliveries from it are refused with 429 and not recorded
         * (BE2-08). Counted per instance.
         */
        @Min(1) @DefaultValue("30") int rejectedWebhooksPerMinute) {
}
