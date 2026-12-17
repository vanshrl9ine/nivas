package com.nivas.gateway.contract;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

/**
 * The load balancer's health check at the edge survives a Redis outage (review B1-W1-1, written red first).
 *
 * <p>The rate limiter fails open so that Redis cannot take the site down. If the bare public
 * {@code /actuator/health} reported the aggregate, which includes Redis, every gateway would answer 503 at once
 * and the load balancer would drain them all. Redis is unreachable here (port 1), so no Docker is needed.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = { "spring.data.redis.port=1", "spring.data.redis.timeout=100ms" })
@ExtendWith(EdgeTrustContractIT.Pending.class)
class EdgeHealthContractIT {

    @LocalServerPort
    int port;

    private final HttpClient client = HttpClient.newHttpClient();

    /** B1-W1-1: Redis down, the public health check is still 200 {"status":"UP"} and says nothing more. */
    @Test
    void bareHealthStaysUpWhenRedisIsDown() throws Exception {
        HttpResponse<String> r = client.send(HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + "/actuator/health")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).isEqualTo("{\"status\":\"UP\"}");
        assertThat(r.headers().firstValue("Cache-Control")).hasValueSatisfying(
                v -> assertThat(v).contains("no-store"));
    }
}
