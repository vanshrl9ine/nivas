package com.nivas.gateway;

import java.util.List;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;

/**
 * CORS at the edge, once. Browsers only ever talk to the gateway, so this is
 * the policy they see; services keep their own for direct local development.
 */
@Configuration
public class CorsConfig {

    @Bean
    CorsFilter corsFilter(EdgeProperties properties) {
        CorsConfiguration cors = new CorsConfiguration();
        cors.setAllowedOrigins(properties.allowedOrigins());
        cors.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        // X-Viewer-Id: an anonymous visitor's own random id, which keeps their
        // "recently viewed" trail apart from others behind the same address.
        cors.setAllowedHeaders(List.of("Authorization", "Content-Type", "Idempotency-Key", "X-Request-Id",
                "X-Viewer-Id"));
        // Content-Disposition: so a fetched download (the leads CSV) can use the
        // file name the server chose.
        cors.setExposedHeaders(List.of("X-Request-Id", "Retry-After", "Content-Disposition"));
        // Bearer tokens, not cookies: no credentials mode needed.
        cors.setAllowCredentials(false);
        cors.setMaxAge(3600L);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", cors);
        return new CorsFilter(source);
    }
}
