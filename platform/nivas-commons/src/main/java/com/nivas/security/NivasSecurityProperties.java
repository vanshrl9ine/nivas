package com.nivas.security;

import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * How a service validates the tokens it is handed.
 *
 * <p>Exactly one key source is used: an inline {@code public-key} (PEM) wins when
 * set, which is what tests and single-key deployments use; otherwise keys are
 * fetched from {@code jwk-set-uri} and cached, which is what lets identity-service
 * rotate its signing key without redeploying anything else.
 *
 * @param issuer         the {@code iss} every accepted token must carry
 * @param jwkSetUri      identity-service's {@code /.well-known/jwks.json}
 * @param publicKey      RSA public key, PEM, as an alternative to the JWK set
 * @param allowedOrigins browser origins allowed by CORS
 */
@ConfigurationProperties(prefix = "nivas.security")
public record NivasSecurityProperties(
        @DefaultValue("nivas") String issuer,
        String jwkSetUri,
        String publicKey,
        @DefaultValue({ "http://localhost:*", "http://127.0.0.1:*" }) List<String> allowedOrigins) {
}
