package com.nivas.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtDecoder;

import com.nivas.auth.jwt.JwtService;
import com.nivas.auth.jwt.SigningKeys;
import com.nivas.client.ServiceTokenProvider;
import com.nivas.security.TokenClaims;
import com.nivas.security.AuthorizationRules;
import com.nivas.security.NivasJwtDecoders;

@Configuration(proxyBeanMethods = false)
public class IdentitySecurityConfig {

    /**
     * identity-service verifies with its own key directly rather than fetching its
     * own JWK set over HTTP — the shared validation rules are the same either way.
     */
    @Bean
    JwtDecoder jwtDecoder(SigningKeys keys, IdentityProperties properties) {
        return NivasJwtDecoders.forPublicKey(keys.currentPublicKey(), properties.issuer());
    }

    @Bean
    AuthorizationRules identityRules() {
        return registry -> registry
                .requestMatchers(HttpMethod.POST, "/api/v1/auth/register", "/api/v1/auth/login",
                        "/api/v1/auth/refresh", "/api/v1/auth/logout",
                        "/api/v1/auth/otp/request", "/api/v1/auth/otp/verify",
                        "/api/v1/auth/password/forgot", "/api/v1/auth/password/reset",
                        // BE3-16: the link token is the credential (the web page POSTs it after a click).
                        "/api/v1/auth/email/verify")
                .permitAll()
                // Authenticates with client credentials in the body, not a bearer token.
                .requestMatchers(HttpMethod.POST, "/oauth2/token").permitAll()
                .requestMatchers(HttpMethod.GET, "/.well-known/jwks.json").permitAll()
                // About the signed-in person. A service token is authenticated but
                // has no person behind it (its principal is not an AppUserPrincipal),
                // so without this it reached the controller with a null principal
                // and failed as a 500.
                .requestMatchers("/api/v1/auth/me", "/api/v1/auth/me/**", "/api/v1/auth/logout-all")
                .hasAnyAuthority(java.util.Arrays.stream(com.nivas.contracts.identity.Role.values())
                        .map(com.nivas.contracts.identity.Role::authority).toArray(String[]::new));
    }

    /**
     * identity-service calls otp-service too, but has no need to fetch a token
     * from itself over HTTP: it holds the signing key, so it mints its own.
     */
    @Bean
    ServiceTokenProvider serviceTokenProvider(JwtService jwtService) {
        return () -> jwtService.issueServiceToken("identity-service", TokenClaims.SCOPE_INTERNAL);
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        // Strength 12 rather than the default 10: roughly 4x the work per hash,
        // still well under 250ms on modern hardware and only paid on login.
        return new BCryptPasswordEncoder(12);
    }
}
