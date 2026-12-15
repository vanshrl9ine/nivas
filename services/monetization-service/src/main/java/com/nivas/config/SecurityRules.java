package com.nivas.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;

import com.nivas.security.AuthorizationRules;

@Configuration(proxyBeanMethods = false)
public class SecurityRules {

    /**
     * The pricing page is public, and the payment provider's webhook cannot
     * carry a bearer token — it is authenticated by its HMAC signature instead
     * (see {@code OrderService.handleWebhook}).
     */
    @Bean
    AuthorizationRules monetizationRules() {
        return registry -> registry
                .requestMatchers(HttpMethod.GET, "/api/v1/packages").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/v1/payments/webhook").permitAll();
    }
}
