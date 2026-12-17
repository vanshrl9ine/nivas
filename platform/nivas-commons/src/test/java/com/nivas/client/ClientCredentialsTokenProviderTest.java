package com.nivas.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import com.sun.net.httpserver.HttpServer;

/** B1-W3-5: the token fetch is bounded, and a best-effort caller never waits for it. */
class ClientCredentialsTokenProviderTest {

    private final AtomicLong stallMillis = new AtomicLong();
    private final AtomicInteger issued = new AtomicInteger();
    private HttpServer identity;

    private ClientCredentialsTokenProvider provider(Duration timeout) throws IOException {
        identity = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        identity.createContext("/oauth2/token", exchange -> {
            try {
                Thread.sleep(stallMillis.get());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] body = ("{\"access_token\":\"t" + issued.incrementAndGet() + "\",\"expires_in\":300}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        identity.setExecutor(Executors.newCachedThreadPool());
        identity.start();
        var client = new ServiceClientProperties.Client("listing-service", "secret",
                "http://127.0.0.1:" + identity.getAddress().getPort() + "/oauth2/token");
        return new ClientCredentialsTokenProvider(RestClient.builder(), client,
                new ServiceClientProperties.Timeouts(timeout, timeout), Clock.systemUTC());
    }

    @AfterEach
    void stop() {
        identity.stop(0);
    }

    @Test
    void aHungTokenEndpointTimesOut() throws IOException {
        ClientCredentialsTokenProvider tokens = provider(Duration.ofMillis(200));
        stallMillis.set(5000);
        long started = System.nanoTime();
        assertThatThrownBy(tokens::token).isInstanceOf(RuntimeException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(3));
    }

    @Test
    void tokenIfReadyNeverWaitsAndRefreshesInTheBackground() throws Exception {
        ClientCredentialsTokenProvider tokens = provider(Duration.ofSeconds(2));
        stallMillis.set(500);
        long started = System.nanoTime();
        assertThat(tokens.tokenIfReady()).isEmpty();
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(200));

        Optional<String> ready = Optional.empty();
        for (int i = 0; i < 50 && ready.isEmpty(); i++) {
            Thread.sleep(100);
            ready = tokens.tokenIfReady();
        }
        assertThat(ready).contains("t1");
        assertThat(tokens.token()).isEqualTo("t1");
        assertThat(issued).hasValue(1);
    }
}
