package com.nivas.client;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.locks.ReentrantLock;

import org.springframework.http.MediaType;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;

import tools.jackson.databind.JsonNode;

/**
 * Obtains and caches this service's own access token (OAuth2 client_credentials).
 *
 * <p>One token is shared by every outbound call until it is close to expiry, so
 * identity-service sees one request per service instance every few minutes, not
 * one per call. The refresh margin keeps a token from expiring in flight.
 *
 * <p>A lock rather than {@code synchronized}: callers run on virtual threads, and
 * blocking I/O inside a monitor would pin the carrier thread.
 */
public class ClientCredentialsTokenProvider implements ServiceTokenProvider {

    private static final Duration REFRESH_MARGIN = Duration.ofSeconds(30);

    private final RestClient restClient;
    private final ServiceClientProperties.Client client;
    private final Clock clock;
    private final ReentrantLock lock = new ReentrantLock();

    private volatile String token;
    private volatile Instant expiresAt = Instant.EPOCH;

    public ClientCredentialsTokenProvider(RestClient.Builder builder, ServiceClientProperties.Client client, Clock clock) {
        this.restClient = builder.build();
        this.client = client;
        this.clock = clock;
    }

    @Override
    public String token() {
        if (isFresh()) {
            return token;
        }
        lock.lock();
        try {
            if (!isFresh()) {
                fetch();
            }
            return token;
        } finally {
            lock.unlock();
        }
    }

    /** Drops the cached token, e.g. after a 401 that suggests the key rotated. */
    @Override
    public void invalidate() {
        expiresAt = Instant.EPOCH;
    }

    private boolean isFresh() {
        return token != null && clock.instant().isBefore(expiresAt.minus(REFRESH_MARGIN));
    }

    private void fetch() {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", "client_credentials");
        form.add("client_id", client.id());
        form.add("client_secret", client.secret());
        form.add("scope", "internal");

        JsonNode response = restClient.post()
                .uri(client.tokenUri())
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(form)
                .retrieve()
                .body(JsonNode.class);

        if (response == null || !response.hasNonNull("access_token")) {
            throw new IllegalStateException("Token endpoint returned no access_token");
        }
        token = response.get("access_token").asString();
        long expiresIn = response.path("expires_in").asLong(300);
        expiresAt = clock.instant().plusSeconds(expiresIn);
    }
}
