package com.nivas.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jpa.repository.config.EnableJpaAuditing;
import org.springframework.http.HttpMethod;
import org.springframework.scheduling.annotation.EnableScheduling;

import com.nivas.security.AuthorizationRules;

/**
 * Service-local wiring.
 *
 * <p>Auditing is enabled here because the platform does not do it, and without
 * it {@code AuditableEntity.createdAt} stays null and the insert fails. Scheduling
 * is enabled explicitly for the follow-up job rather than relying on the outbox
 * auto-configuration happening to switch it on.
 */
@Configuration(proxyBeanMethods = false)
@EnableJpaAuditing
@EnableScheduling
public class LeadServiceConfig {

    /**
     * Submitting an enquiry is open to anonymous callers (see LeadController);
     * everything else, including reading a listing's enquiries, needs a token.
     */
    @Bean
    AuthorizationRules leadAuthorizationRules() {
        return r -> r.requestMatchers(HttpMethod.POST, "/api/v1/properties/*/leads",
                "/api/v1/properties/*/leads/otp").permitAll();
    }
}
