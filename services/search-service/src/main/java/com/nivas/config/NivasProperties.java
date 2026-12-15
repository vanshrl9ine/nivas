package com.nivas.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * search-service's knobs, bound once and validated at startup so a typo fails
 * the boot rather than the first request.
 */
@ConfigurationProperties(prefix = "nivas")
@Validated
public record NivasProperties(
        @Valid @NotNull RateLimit rateLimit,
        @Valid @NotNull Search search) {

    public record RateLimit(
            @Valid @NotNull Rule search,
            /*
             * Type-ahead gets its own bucket. Sharing the search one would mean
             * typing "koramangala" burns eleven search permits before the user
             * has even pressed enter.
             */
            @Valid @NotNull Rule suggest) {

        public record Rule(@Min(1) int permits, @NotNull Duration window) {
        }
    }

    public record Search(
            @Min(1) @DefaultValue("100") int maxPageSize,
            @Min(1) @DefaultValue("20") int defaultPageSize) {
    }
}
