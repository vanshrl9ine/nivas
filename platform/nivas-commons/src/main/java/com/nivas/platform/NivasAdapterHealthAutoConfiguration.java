package com.nivas.platform;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

/**
 * Readiness details for vendor adapters that live in more than one service's
 * reach (tech-design §A5.0): {@code payments: enabled|disabled} in the service
 * that has a payment gateway (monetization). Never a host, key or gateway
 * secret. A service lists the contributor in its readiness group
 * ({@code management.endpoint.health.group.readiness.include}).
 */
@AutoConfiguration
@ConditionalOnClass(HealthIndicator.class)
public class NivasAdapterHealthAutoConfiguration {

    /** "enabled" exactly when paid plans are on (the post-deploy smoke checks this). */
    @Bean
    @ConditionalOnProperty(name = "nivas.payments.gateway")
    HealthIndicator paymentsHealthIndicator(Environment environment) {
        return () -> Health.up().withDetail("payments",
                environment.getProperty("nivas.payments.paid-plans-enabled", Boolean.class, false)
                        ? "enabled" : "disabled").build();
    }
}
