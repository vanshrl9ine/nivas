package com.nivas.gateway;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * The edge. Routes are declared in {@code application.yml}; this module adds
 * only what has to happen once, at the boundary, for every request.
 *
 * <p>It deliberately does <em>not</em> authenticate. Each service verifies the
 * bearer token itself against identity-service's published keys, so nothing
 * behind the gateway trusts a header the gateway (or anyone who reaches a
 * service directly) could set. A gateway that "already checked" the token is
 * exactly the assumption that turns one misrouted request into a breach.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class GatewayApplication {

    public static void main(String[] args) {
        SpringApplication.run(GatewayApplication.class, args);
    }
}
