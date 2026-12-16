package com.nivas.client;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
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
 * blocking I/O inside a monitor would pin the carrier thread. The token
 * endpoint is called with the {@code nivas.http} connect and read timeouts, so a
 * hung identity-service cannot hold callers (and the lock) indefinitely.
 */
public class ClientCredentialsTokenProvider implements ServiceTokenProvider {

    private static final Logger log = LoggerFactory.getLogger(ClientCredentialsTokenProvider.class);
    private static final Duration REFRESH_MARGIN = Duration.ofSeconds(30);

    private final RestClient restClient;
    private final ServiceClientProperties.Client client;
    private final Clock clock;
    private final ReentrantLock lock = new ReentrantLock();
    private final AtomicBoolean refreshing = new AtomicBoolean();

    private volatile String token;
    private volatile Instant expiresAt = Instant.EPOCH;

    public ClientCredentialsTokenProvider(RestClient.Builder builder, ServiceClientProperties.Client client,
            ServiceClientProperties.Timeouts timeouts, Clock clock) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(timeouts.connectTimeout());
        factory.setReadTimeout(timeouts.readTimeout());
        this.restClient = builder.clone().requestFactory(factory).build();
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

    /**
     * The cached token while it is still valid, starting a background refresh
     * once it is inside the refresh margin; empty when there is none yet or it
     * has expired, after starting that refresh. Never blocks.
     */
    @Override
    public Optional<String> tokenIfReady() {
        String current = token;
        boolean valid = current != null && clock.instant().isBefore(expiresAt);
        if (!isFresh()) {
            refreshInBackground();
        }
        return valid ? Optional.of(current) : Optional.empty();
    }

    private void refreshInBackground() {
        if (!refreshing.compareAndSet(false, true)) {
            return;
        }
        Thread.ofVirtual().name("service-token-refresh").start(() -> {
            try {
                token();
            } catch (RuntimeException e) {
                log.warn("Service token refresh failed: {}", e.toString());
            } finally {
                refreshing.set(false);
            }
        });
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
