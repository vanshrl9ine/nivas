package com.nivas.auth;

import java.util.Map;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.auth.jwt.JwtService;
import com.nivas.client.ServiceClientRegistry;
import com.nivas.security.TokenClaims;

import io.swagger.v3.oas.annotations.Hidden;

/**
 * OAuth2 {@code client_credentials} for service-to-service calls, and nothing else.
 *
 * <p>Deliberately not a full authorization server: there are no user consent
 * screens, no authorization codes, no third-party clients. The only question it
 * answers is "is this really lead-service?", and the answer is a short-lived
 * token with {@code scope=internal}. Hidden from the public API docs.
 *
 * <p>Errors follow RFC 6749 §5.2 so standard clients understand them.
 */
@RestController
@Hidden
public class TokenEndpoint {

    /**
     * Supports {@code {bcrypt}}, {@code {noop}} (tests only) and the other
     * delegating prefixes, so a hash can be upgraded without changing code.
     */
    private final PasswordEncoder secrets = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    private final ServiceClientRegistry clients;
    private final JwtService jwtService;

    public TokenEndpoint(ServiceClientRegistry clients, JwtService jwtService) {
        this.clients = clients;
        this.jwtService = jwtService;
    }

    @PostMapping(path = "/oauth2/token", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public ResponseEntity<Map<String, Object>> token(
            @RequestParam("grant_type") String grantType,
            @RequestParam("client_id") String clientId,
            @RequestParam("client_secret") String clientSecret,
            @RequestParam(value = "scope", required = false) String scope) {

        if (!"client_credentials".equals(grantType)) {
            return error(HttpStatus.BAD_REQUEST, "unsupported_grant_type");
        }
        boolean valid = clients.secretHash(clientId)
                .map(hash -> secrets.matches(clientSecret, hash))
                .orElse(false);
        if (!valid) {
            return error(HttpStatus.UNAUTHORIZED, "invalid_client");
        }
        if (scope != null && !scope.isBlank() && !TokenClaims.SCOPE_INTERNAL.equals(scope)) {
            return error(HttpStatus.BAD_REQUEST, "invalid_scope");
        }

        String token = jwtService.issueServiceToken(clientId, TokenClaims.SCOPE_INTERNAL);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(Map.of(
                        "access_token", token,
                        "token_type", "Bearer",
                        "expires_in", jwtService.serviceTokenTtl().toSeconds(),
                        "scope", TokenClaims.SCOPE_INTERNAL));
    }

    private static ResponseEntity<Map<String, Object>> error(HttpStatus status, String code) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(Map.of("error", code));
    }
}
