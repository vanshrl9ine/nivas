package com.nivas.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;

import com.nivas.security.AuthorizationRules;

/**
 * Search is browsing, and browsing is public. Rate limits, not authentication,
 * are what protect these endpoints.
 */
@Configuration
public class SearchSecurityConfig {

    @Bean
    AuthorizationRules searchRoutes() {
        return auth -> auth
                .requestMatchers(HttpMethod.GET, "/api/v1/search/**", "/api/v1/home/**",
                        "/api/v1/properties/*/similar", "/api/v1/seo/sitemap/buckets").permitAll()
                // POST only because criteria and messages belong in a body.
                .requestMatchers(HttpMethod.POST, "/api/v1/assistant/search").permitAll()
                .requestMatchers(HttpMethod.DELETE, "/api/v1/assistant/conversation").permitAll();
    }
}
