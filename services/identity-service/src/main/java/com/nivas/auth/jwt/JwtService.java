package com.nivas.auth.jwt;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.stereotype.Service;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nivas.config.IdentityProperties;
import com.nivas.contracts.identity.Role;
import com.nivas.security.TokenClaims;

/**
 * Mints the three kinds of token, and parses the one kind only this service reads.
 *
 * <p>Access tokens are short-lived and self-contained — every service verifies
 * them with no call back here, which is what lets the rest of the system scale
 * without identity-service on the hot path. Refresh tokens are long-lived and
 * therefore tracked server-side (see {@link com.nivas.auth.RefreshTokenStore}):
 * a stateless month-long token cannot be revoked, and "sign out everywhere" has
 * to mean something.
 *
 * <p>Service tokens are what one service presents to another. They carry a scope
 * instead of a role, and the {@code typ} claim keeps any of the three from being
 * used as another.
 */
@Service
public class JwtService {

    private final JwtEncoder encoder;
    private final NimbusJwtDecoder refreshDecoder;
    private final String issuer;
    private final String keyId;
    private final Duration accessTtl;
    private final Duration refreshTtl;
    private final Duration serviceTtl;

    public JwtService(SigningKeys keys, IdentityProperties properties) {
        this.encoder = new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(keys.current())));
        this.issuer = properties.issuer();
        this.keyId = keys.current().getKeyID();
        this.accessTtl = properties.accessTokenTtl();
        this.refreshTtl = properties.refreshTokenTtl();
        this.serviceTtl = properties.serviceTokenTtl();

        this.refreshDecoder = NimbusJwtDecoder.withPublicKey(keys.currentPublicKey()).build();
        this.refreshDecoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(issuer),
                jwt -> TokenClaims.TYPE_REFRESH.equals(jwt.getClaimAsString(TokenClaims.TYPE))
                        ? OAuth2TokenValidatorResult.success()
                        // Without this a 15-minute access token could be used to
                        // mint new pairs, or — worse, the other way round — a
                        // refresh token would be accepted wherever access is.
                        : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token",
                                "Expected a refresh token", null))));
    }

    public String issueAccessToken(UUID userId, String email, Role role) {
        return encode(JwtClaimsSet.builder()
                .subject(userId.toString())
                .claim(TokenClaims.EMAIL, email == null ? "" : email)
                .claim(TokenClaims.ROLE, role.name())
                .claim(TokenClaims.TYPE, TokenClaims.TYPE_ACCESS), accessTtl);
    }

    /**
     * @param tokenId the jti this token is tracked under; the caller stores it so
     *                the token can later be revoked
     */
    public String issueRefreshToken(UUID userId, UUID tokenId) {
        return encode(JwtClaimsSet.builder()
                .subject(userId.toString())
                .id(tokenId.toString())
                .claim(TokenClaims.TYPE, TokenClaims.TYPE_REFRESH), refreshTtl);
    }

    public String issueServiceToken(String clientId, String scope) {
        return encode(JwtClaimsSet.builder()
                .subject(clientId)
                .claim(TokenClaims.SCOPE, scope)
                .claim(TokenClaims.TYPE, TokenClaims.TYPE_SERVICE), serviceTtl);
    }

    /** Verifies signature, issuer, expiry and type. */
    public ParsedToken parseRefreshToken(String token) {
        Jwt jwt;
        try {
            jwt = refreshDecoder.decode(token);
        } catch (org.springframework.security.oauth2.jwt.JwtException ex) {
            throw ex;
        }
        if (jwt.getId() == null) {
            throw new JwtException("Refresh token without an id");
        }
        return new ParsedToken(UUID.fromString(jwt.getSubject()), UUID.fromString(jwt.getId()),
                jwt.getExpiresAt());
    }

    public Duration accessTokenTtl() {
        return accessTtl;
    }

    public Duration refreshTokenTtl() {
        return refreshTtl;
    }

    public Duration serviceTokenTtl() {
        return serviceTtl;
    }

    private String encode(JwtClaimsSet.Builder claims, Duration ttl) {
        Instant now = Instant.now();
        JwtClaimsSet set = claims.issuer(issuer).issuedAt(now).expiresAt(now.plus(ttl)).build();
        JwsHeader header = JwsHeader.with(SignatureAlgorithm.RS256).keyId(keyId).build();
        return encoder.encode(JwtEncoderParameters.from(header, set)).getTokenValue();
    }

    public record ParsedToken(UUID userId, UUID tokenId, Instant expiresAt) {
    }
}
