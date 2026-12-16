package com.nivas.platform;

import java.util.List;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import com.nivas.security.AuthorizationRules;
import com.nivas.security.NivasJwtAuthenticationConverter;
import com.nivas.security.NivasJwtDecoders;
import com.nivas.security.NivasSecurityProperties;
import com.nivas.security.TokenClaims;

/**
 * The security model every service shares: stateless, bearer-token only, and
 * verified locally against identity-service's public keys.
 *
 * <p>No service trusts a header set by the gateway. A request that reached a
 * service by any route — around the gateway, from inside the cluster — is held
 * to the same check, because the token itself is the proof (ADR 0008, rule 4).
 *
 * <p>A service customises only its public routes, by declaring an
 * {@link AuthorizationRules} bean. identity-service, which also <em>issues</em>
 * tokens, still validates through this same chain.
 */
@AutoConfiguration(beforeName = {
        "org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration",
        "org.springframework.boot.security.autoconfigure.actuate.web.servlet.ManagementWebSecurityAutoConfiguration",
        "org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration",
        "org.springframework.boot.security.oauth2.server.resource.autoconfigure.servlet.OAuth2ResourceServerAutoConfiguration",
        "org.springframework.boot.security.oauth2.server.resource.autoconfigure.servlet.OAuth2ResourceServerJwtAutoConfiguration" })
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@EnableConfigurationProperties(NivasSecurityProperties.class)
@EnableWebSecurity
@EnableMethodSecurity
public class NivasSecurityAutoConfiguration {

    private static final String[] ALWAYS_PUBLIC = {
            // Load balancers and Prometheus cannot hold a token. In production the
            // management port is bound to the internal network only.
            "/actuator/health/**", "/actuator/info", "/actuator/prometheus",
            "/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html"
    };

    @Bean
    @ConditionalOnMissingBean
    JwtDecoder jwtDecoder(NivasSecurityProperties properties) {
        if (properties.publicKey() != null && !properties.publicKey().isBlank()) {
            return NivasJwtDecoders.forPublicKey(NivasJwtDecoders.parsePublicKey(properties.publicKey()),
                    properties.issuer());
        }
        if (properties.jwkSetUri() != null && !properties.jwkSetUri().isBlank()) {
            return NivasJwtDecoders.forJwkSetUri(properties.jwkSetUri(), properties.issuer());
        }
        throw new IllegalStateException(
                "Set nivas.security.jwk-set-uri (or nivas.security.public-key) so tokens can be verified");
    }

    @Bean
    @ConditionalOnMissingBean(SecurityFilterChain.class)
    SecurityFilterChain nivasSecurityFilterChain(HttpSecurity http, ObjectProvider<AuthorizationRules> rules,
            CorsConfigurationSource corsConfigurationSource) throws Exception {
        AuthorizationRules serviceRules = rules.getIfAvailable(() -> AuthorizationRules.NONE);

        return http
                // No cookies authenticate anything, so there is no CSRF vector: a
                // bearer token is never attached by the browser on its own.
                .csrf(AbstractHttpConfigurer::disable)
                .cors(cors -> cors.configurationSource(corsConfigurationSource))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> {
                    auth.requestMatchers(HttpMethod.OPTIONS, "/**").permitAll();
                    auth.requestMatchers(ALWAYS_PUBLIC).permitAll();
                    // Service-to-service surface. Not reachable through the gateway
                    // either (it routes /api/** only), but that is defence in depth,
                    // not the control.
                    auth.requestMatchers("/internal/**").hasAuthority(TokenClaims.AUTHORITY_INTERNAL);
                    auth.requestMatchers("/actuator/**").hasRole("ADMIN");
                    auth.requestMatchers("/api/v1/admin/**").hasRole("ADMIN");
                    serviceRules.apply(auth);
                    auth.anyRequest().authenticated();
                })
                .oauth2ResourceServer(oauth -> oauth
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(new NivasJwtAuthenticationConverter()))
                        .authenticationEntryPoint((request, response, ex) -> problem(response, 401,
                                "Unauthorized", "Authentication is required", "unauthenticated")))
                .exceptionHandling(handling -> handling
                        .authenticationEntryPoint((request, response, ex) -> problem(response, 401,
                                "Unauthorized", "Authentication is required", "unauthenticated"))
                        .accessDeniedHandler((request, response, ex) -> problem(response, 403,
                                "Forbidden", "You do not have access to this resource", "forbidden")))
                .build();
    }

    @Bean
    @ConditionalOnMissingBean
    CorsConfigurationSource corsConfigurationSource(NivasSecurityProperties properties) {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOriginPatterns(properties.allowedOrigins());
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        config.setAllowedHeaders(List.of("*"));
        config.setExposedHeaders(List.of("Retry-After", "X-Total-Count"));
        config.setMaxAge(3600L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        return source;
    }

    private static void problem(jakarta.servlet.http.HttpServletResponse response, int status, String title,
            String detail, String code) throws java.io.IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.getWriter().write("""
                {"type":"about:blank","title":"%s","status":%d,"detail":"%s","code":"%s","timestamp":"%s"}"""
                .formatted(title, status, detail, code, java.time.Instant.now()));
    }
}
