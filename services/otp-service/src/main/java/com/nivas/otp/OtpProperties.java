package com.nivas.otp;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * @param pepper       HMAC key the stored digests are computed with. It lives in
 *                     configuration, not Redis, so a copy of Redis alone is not
 *                     enough to brute-force the million possible codes offline
 * @param codeTtl      how long a code stays valid
 * @param cooldown     minimum gap between two codes to one address
 * @param maxAttempts  wrong guesses allowed before the code is destroyed
 */
@ConfigurationProperties(prefix = "nivas.otp")
@Validated
public record OtpProperties(
        @NotBlank @Size(min = 32, message = "The OTP pepper must be at least 32 characters") String pepper,
        @DefaultValue("10m") Duration codeTtl,
        @DefaultValue("30s") Duration cooldown,
        @Min(1) @DefaultValue("5") int maxAttempts,
        @Min(1) @DefaultValue("5") int hourlyLimit,
        @Min(1) @DefaultValue("10") int dailyLimit) {
}
