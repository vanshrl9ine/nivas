package com.nivas.auth;

import java.time.Duration;
import java.util.Map;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.auth.jwt.SigningKeys;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

/**
 * The public keys every other service verifies tokens with.
 *
 * <p>Cacheable for a few minutes: verifiers cache keys anyway and refetch on an
 * unknown {@code kid}, so this endpoint sees a trickle, not every request.
 */
@RestController
@Tag(name = "Keys", description = "Token verification keys (JWK set)")
public class JwksController {

    private final SigningKeys keys;

    public JwksController(SigningKeys keys) {
        this.keys = keys;
    }

    @GetMapping("/.well-known/jwks.json")
    @Operation(summary = "Public signing keys, as a JWK set")
    public ResponseEntity<Map<String, Object>> jwks() {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.maxAge(Duration.ofMinutes(5)).cachePublic())
                .body(keys.publicJwkSet());
    }
}
