package com.nivas.config;

import java.time.Duration;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/**
 * identity-service's own settings.
 *
 * @param issuer          the {@code iss} of every token; must match what the
 *                        other services are configured to accept
 * @param signingKey      RSA private key, PKCS#8 PEM. Unset in development, in
 *                        which case a key is generated at startup — fine for one
 *                        instance, wrong for two, and logged loudly
 * @param keyId           the {@code kid} published with the key; change it when
 *                        rotating so verifiers fetch the new key
 * @param retiredPublicKeys previous public keys (PEM) still published in the JWK
 *                        set during a rotation, so tokens signed just before the
 *                        switch keep verifying until they expire
 */
@ConfigurationProperties(prefix = "nivas.identity")
@Validated
public record IdentityProperties(
        @NotBlank @DefaultValue("nivas") String issuer,
        String signingKey,
        @NotBlank @DefaultValue("nivas-dev") String keyId,
        @DefaultValue List<String> retiredPublicKeys,
        @NotNull @DefaultValue("15m") Duration accessTokenTtl,
        @NotNull @DefaultValue("30d") Duration refreshTokenTtl,
        @NotNull @DefaultValue("5m") Duration serviceTokenTtl) {
}
