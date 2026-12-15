package com.nivas.security;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Set;

import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

/**
 * Builds the token decoder every service uses, with the same validation rules
 * whichever way the key is supplied: signature, issuer, expiry, and a
 * {@code typ} that is allowed to call an API.
 */
public final class NivasJwtDecoders {

    /** Kinds of token that may call an API. A refresh token may not. */
    private static final Set<String> CALLABLE_TYPES = Set.of(TokenClaims.TYPE_ACCESS, TokenClaims.TYPE_SERVICE);

    private NivasJwtDecoders() {
    }

    public static JwtDecoder forPublicKey(RSAPublicKey key, String issuer) {
        return withValidation(NimbusJwtDecoder.withPublicKey(key).build(), issuer);
    }

    /**
     * Keys are fetched lazily and cached; an unknown {@code kid} triggers a
     * refetch, which is how a rotated key is picked up without a redeploy.
     */
    public static JwtDecoder forJwkSetUri(String jwkSetUri, String issuer) {
        return withValidation(NimbusJwtDecoder.withJwkSetUri(jwkSetUri).build(), issuer);
    }

    private static JwtDecoder withValidation(NimbusJwtDecoder decoder, String issuer) {
        OAuth2TokenValidator<Jwt> type = jwt -> CALLABLE_TYPES.contains(jwt.getClaimAsString(TokenClaims.TYPE))
                ? OAuth2TokenValidatorResult.success()
                : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token",
                        "This kind of token cannot be used to call an API", null));
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(issuer), type));
        return decoder;
    }

    public static RSAPublicKey parsePublicKey(String pem) {
        try {
            String base64 = pem.replaceAll("-----(BEGIN|END) PUBLIC KEY-----", "").replaceAll("\\s", "");
            byte[] der = Base64.getDecoder().decode(base64.getBytes(StandardCharsets.US_ASCII));
            return (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(der));
        } catch (Exception ex) {
            throw new IllegalStateException("nivas.security.public-key is not a valid RSA public key (PEM)", ex);
        }
    }
}
