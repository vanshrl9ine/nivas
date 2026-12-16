package com.nivas.testsupport;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

import com.nivas.contracts.identity.Role;

/**
 * Tokens for tests, signed with the fixed test key in this jar.
 *
 * <p>A service under test is configured with {@link #PUBLIC_KEY_PEM} (see
 * {@code nivas-test.yml}) and verifies these exactly as it would verify a token
 * from identity-service. The claims mirror what identity-service issues; if they
 * ever diverge the identity-service contract test fails.
 */
public final class TestTokens {

    public static final String ISSUER = "nivas";
    public static final String PUBLIC_KEY_PEM = read("nivas-test-public-key.pem");
    public static final String PRIVATE_KEY_PEM = read("nivas-test-signing-key.pem");

    /**
     * Built from an explicit JWK carrying {@code kid=test}. {@code withKeyPair}
     * produces a key without an id, and the encoder then cannot select a key
     * for a header that names one ("Failed to select a JWK signing key").
     */
    private static final NimbusJwtEncoder ENCODER = new NimbusJwtEncoder(new com.nimbusds.jose.jwk.source.ImmutableJWKSet<>(
            new com.nimbusds.jose.jwk.JWKSet(new com.nimbusds.jose.jwk.RSAKey.Builder(publicKey())
                    .privateKey(privateKey()).keyID("test").build())));

    private TestTokens() {
    }

    public static String user(UUID userId, Role role) {
        return user(userId, userId + "@example.test", role);
    }

    public static String user(UUID userId, String email, Role role) {
        return encode(JwtClaimsSet.builder()
                .subject(userId.toString())
                .claim("email", email)
                .claim("role", role.name())
                .claim("typ", "access"));
    }

    /** A service-to-service token with the internal scope. */
    public static String service(String clientId) {
        return encode(JwtClaimsSet.builder()
                .subject(clientId)
                .claim("scope", "internal")
                .claim("typ", "service"));
    }

    /** A refresh token; services must reject it. */
    public static String refresh(UUID userId) {
        return encode(JwtClaimsSet.builder()
                .subject(userId.toString())
                .id(UUID.randomUUID().toString())
                .claim("typ", "refresh"));
    }

    public static String bearer(String token) {
        return "Bearer " + token;
    }

    private static String encode(JwtClaimsSet.Builder claims) {
        Instant now = Instant.now();
        JwtClaimsSet set = claims.issuer(ISSUER).issuedAt(now).expiresAt(now.plus(Duration.ofMinutes(15))).build();
        return ENCODER.encode(JwtEncoderParameters.from(
                JwsHeader.with(SignatureAlgorithm.RS256).keyId("test").build(), set)).getTokenValue();
    }

    public static RSAPublicKey publicKey() {
        try {
            return (RSAPublicKey) KeyFactory.getInstance("RSA")
                    .generatePublic(new X509EncodedKeySpec(der(PUBLIC_KEY_PEM)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    public static RSAPrivateKey privateKey() {
        try {
            return (RSAPrivateKey) KeyFactory.getInstance("RSA")
                    .generatePrivate(new PKCS8EncodedKeySpec(der(PRIVATE_KEY_PEM)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static byte[] der(String pem) {
        return Base64.getDecoder().decode(pem.replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", ""));
    }

    private static String read(String resource) {
        try (InputStream in = TestTokens.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("Missing test resource " + resource);
            }
            return new String(in.readAllBytes(), StandardCharsets.US_ASCII);
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
