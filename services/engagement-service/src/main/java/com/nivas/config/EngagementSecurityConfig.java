package com.nivas.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;

import com.nivas.security.AuthorizationRules;

/**
 * The public routes. Everything else — the shortlist, saved searches, writing a
 * review — needs a signed-in user.
 */
@Configuration(proxyBeanMethods = false)
public class EngagementSecurityConfig {

    @Bean
    AuthorizationRules engagementAuthorizationRules() {
        return registry -> registry
                // The locality page and a comparison are shareable links, read
                // by people who have not signed up. Reading reviews is browsing;
                // writing one (PUT) still needs a user.
                .requestMatchers(HttpMethod.GET, "/api/v1/localities/*/overview", "/api/v1/localities/*/reviews",
                        "/api/v1/compare").permitAll()
                // Anonymous viewers have a trail too, keyed the way listing-service
                // keys their views — the feature is most useful before sign-up.
                .requestMatchers(HttpMethod.GET, "/api/v1/me/recently-viewed").permitAll()
                // Alert unsubscribe (F-17, DEC-16): the signed token in the link is
                // the credential, so it works from any mail client without sign-in.
                .requestMatchers(HttpMethod.GET, "/api/v1/saved-searches/unsubscribe/preview").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/v1/saved-searches/unsubscribe",
                        "/api/v1/saved-searches/unsubscribe/one-click").permitAll();
    }
}
