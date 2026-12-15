package com.nivas.security;

import org.springframework.security.config.annotation.web.configurers.AuthorizeHttpRequestsConfigurer;

/**
 * A service's own access rules, slotted into the shared filter chain.
 *
 * <p>The shared chain decides <em>how</em> callers authenticate and what is
 * always true (internal endpoints need the internal scope, health is open);
 * each service decides only <em>which of its routes are public</em>. Anything a
 * service does not mention falls through to "authenticated".
 */
@FunctionalInterface
public interface AuthorizationRules {

    void apply(AuthorizeHttpRequestsConfigurer<?>.AuthorizationManagerRequestMatcherRegistry registry);

    AuthorizationRules NONE = registry -> {
    };
}
