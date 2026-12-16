package com.nivas.gateway;

import java.util.Map;

import org.springframework.boot.health.actuate.endpoint.HealthDescriptor;
import org.springframework.boot.health.actuate.endpoint.HealthEndpoint;
import org.springframework.boot.health.contributor.Status;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code GET /actuator/health} on the public port: the readiness status only.
 *
 * <p>This is what the load balancer probes, so it answers from the
 * {@code readiness} group (the application's own readiness state), never the
 * aggregate: the aggregate includes Redis, and a Redis outage must not make
 * every gateway fail its check at once and drain the whole site. The rate
 * limiter fails open for the same reason (B1-W1-1).
 *
 * <p>Actuator itself lives on {@code management.server.port}, so metrics and
 * every other management endpoint are unreachable through the edge (backlog
 * §3.8). Scripts and load-balancer checks that only ask "is the API up?" keep
 * working against the public address; they get {@code {"status":"UP"}} and
 * nothing else, no component names or details.
 */
@RestController
class EdgeHealth {

    private final HealthEndpoint health;

    EdgeHealth(HealthEndpoint health) {
        this.health = health;
    }

    @GetMapping("/actuator/health")
    ResponseEntity<Map<String, String>> health() {
        HealthDescriptor readiness = health.healthForPath("readiness");
        Status status = readiness == null ? Status.UP : readiness.getStatus();
        HttpStatus http = Status.UP.equals(status) ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE;
        return ResponseEntity.status(http).cacheControl(CacheControl.noStore())
                .body(Map.of("status", status.getCode()));
    }
}
