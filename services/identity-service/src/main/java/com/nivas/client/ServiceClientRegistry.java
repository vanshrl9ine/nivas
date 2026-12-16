package com.nivas.client;

import java.util.Map;
import java.util.Optional;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * The services allowed to obtain service tokens, and their secret hashes.
 *
 * <pre>
 * nivas:
 *   service-clients:
 *     lead-service: "{bcrypt}$2a$10$..."
 * </pre>
 *
 * <p>Configuration rather than a table: the set of services changes with a
 * deployment, not at runtime, and secrets belong in the secret store that feeds
 * configuration. Hashes, not secrets, so this file is not itself a credential.
 */
@ConfigurationProperties(prefix = "nivas")
public record ServiceClientRegistry(@DefaultValue Map<String, String> serviceClients) {

    public Optional<String> secretHash(String clientId) {
        return Optional.ofNullable(serviceClients.get(clientId));
    }
}
