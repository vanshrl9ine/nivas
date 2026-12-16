package com.nivas.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;

import com.nivas.security.AuthorizationRules;

/** Which of listing-service's routes are public. Everything else needs a token. */
@Configuration
public class ListingSecurityConfig {

    @Bean
    AuthorizationRules listingRoutes() {
        return auth -> auth
                // These sit under the otherwise-public /properties tree and must be
                // matched BEFORE the wildcard below, or an owner's dashboard and
                // draft listings would be world-readable.
                .requestMatchers(HttpMethod.GET, "/api/v1/properties/mine", "/api/v1/properties/*/manage",
                        "/api/v1/properties/*/quality", "/api/v1/properties/*/viewer")
                .authenticated()
                // The browser's view beacon: anonymous visitors count too.
                .requestMatchers(HttpMethod.POST, "/api/v1/properties/*/views").permitAll()
                // Reporting a listing needs no account (anonymous reports only raise queue priority).
                .requestMatchers(HttpMethod.POST, "/api/v1/properties/*/reports").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/v1/properties/**", "/api/v1/localities/**", "/api/v1/places/**",
                        "/api/v1/seo/**", "/api/v1/media/config")
                .permitAll();
    }
}
