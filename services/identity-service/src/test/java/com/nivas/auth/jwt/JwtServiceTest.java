package com.nivas.auth.jwt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.nivas.config.IdentityProperties;
import com.nivas.contracts.identity.Role;
import com.nivas.security.NivasJwtDecoders;
import com.nivas.testsupport.TestTokens;

/**
 * Tokens as minted by {@link JwtService} and checked by a verifier that knows
 * only what identity-service publishes: the JWK set.
 */
class JwtServiceTest {

    /** One ephemeral 2048-bit key for the whole class; generating one per test is slow. */
    private static final IdentityProperties PROPS = props(null, List.of(), Duration.ofMinutes(15), Duration.ofDays(30));
    private static final SigningKeys KEYS = new SigningKeys(PROPS);

    private final JwtService jwt = new JwtService(KEYS, PROPS);

    private static IdentityProperties props(String signingKey, List<String> retired, Duration accessTtl,
            Duration refreshTtl) {
        return new IdentityProperties("nivas", signingKey, "unit-key", retired, accessTtl, refreshTtl,
                Duration.ofMinutes(5));
    }

    /** What a downstream service would build after fetching the JWK set. */
    private static JwtDecoder verifierFromJwks(SigningKeys keys, String kid) throws Exception {
        JWKSet published = JWKSet.parse(keys.publicJwkSet());
        return NivasJwtDecoders.forPublicKey(published.getKeyByKeyId(kid).toRSAKey().toRSAPublicKey(), "nivas");
    }

    // ---- the published key -------------------------------------------------------------------

    @Test
    void jwkSetPublishesOnlyThePublicHalfWithKidAlgAndUse() throws Exception {
        JWKSet published = JWKSet.parse(KEYS.publicJwkSet());

        assertThat(published.getKeys()).singleElement().satisfies(key -> {
            assertThat(key.getKeyID()).isEqualTo("unit-key");
            assertThat(key.getAlgorithm()).isEqualTo(JWSAlgorithm.RS256);
            assertThat(key.getKeyUse()).isEqualTo(KeyUse.SIGNATURE);
            assertThat(key.isPrivate()).isFalse();
            assertThat(key.toRSAKey().size()).isEqualTo(2048);
        });
        assertThat(KEYS.publicJwkSet().toString()).doesNotContain("\"d\"").doesNotContain("\"p\"");
    }

    @Test
    void accessTokenIsRs256WithKidAndVerifiesAgainstThePublishedKey() throws Exception {
        UUID userId = UUID.randomUUID();
        Instant before = Instant.now().minusSeconds(1);
        String token = jwt.issueAccessToken(userId, "asha@example.test", Role.OWNER);

        SignedJWT signed = SignedJWT.parse(token);
        assertThat(signed.getHeader().getAlgorithm()).isEqualTo(JWSAlgorithm.RS256);
        assertThat(signed.getHeader().getKeyID()).isEqualTo("unit-key");
        RSAKey published = JWKSet.parse(KEYS.publicJwkSet()).getKeyByKeyId("unit-key").toRSAKey();
        assertThat(signed.verify(new RSASSAVerifier(published))).isTrue();

        Jwt decoded = verifierFromJwks(KEYS, "unit-key").decode(token);
        assertThat(decoded.getSubject()).isEqualTo(userId.toString());
        assertThat(decoded.getClaimAsString("iss")).isEqualTo("nivas");
        assertThat(decoded.getClaimAsString("email")).isEqualTo("asha@example.test");
        assertThat(decoded.getClaimAsString("role")).isEqualTo("OWNER");
        assertThat(decoded.getClaimAsString("typ")).isEqualTo("access");
        assertThat(decoded.getIssuedAt()).isAfterOrEqualTo(before.truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
        assertThat(Duration.between(decoded.getIssuedAt(), decoded.getExpiresAt())).isEqualTo(Duration.ofMinutes(15));
        assertThat(jwt.accessTokenTtl()).isEqualTo(Duration.ofMinutes(15));
    }

    @Test
    void phoneOnlyUsersGetAnEmptyEmailClaimRatherThanNone() throws Exception {
        Jwt decoded = verifierFromJwks(KEYS, "unit-key")
                .decode(jwt.issueAccessToken(UUID.randomUUID(), null, Role.SEEKER));
        assertThat(decoded.getClaimAsString("email")).isEmpty();
    }

    /** Test tokens elsewhere in the build claim to mirror these; keep the two in step. */
    @Test
    void claimNamesMatchWhatTestTokensMint() throws Exception {
        UUID userId = UUID.randomUUID();
        var ours = SignedJWT.parse(jwt.issueAccessToken(userId, "a@b.test", Role.AGENT)).getJWTClaimsSet();
        var theirs = SignedJWT.parse(TestTokens.user(userId, "a@b.test", Role.AGENT)).getJWTClaimsSet();
        assertThat(ours.getClaims().keySet()).isEqualTo(theirs.getClaims().keySet());

        var ourService = SignedJWT.parse(jwt.issueServiceToken("x", "internal")).getJWTClaimsSet();
        var theirService = SignedJWT.parse(TestTokens.service("x")).getJWTClaimsSet();
        assertThat(ourService.getClaims().keySet()).isEqualTo(theirService.getClaims().keySet());
    }

    // ---- refresh tokens ----------------------------------------------------------------------

    @Test
    void refreshTokenRoundTripsItsIds() {
        UUID userId = UUID.randomUUID();
        UUID tokenId = UUID.randomUUID();

        JwtService.ParsedToken parsed = jwt.parseRefreshToken(jwt.issueRefreshToken(userId, tokenId));

        assertThat(parsed.userId()).isEqualTo(userId);
        assertThat(parsed.tokenId()).isEqualTo(tokenId);
        assertThat(Duration.between(Instant.now(), parsed.expiresAt()))
                .isBetween(Duration.ofDays(30).minusMinutes(1), Duration.ofDays(30));
    }

    @Test
    void refreshTokensAreNotAcceptedAsAccessTokensAndViceVersa() throws Exception {
        String refresh = jwt.issueRefreshToken(UUID.randomUUID(), UUID.randomUUID());
        assertThatThrownBy(() -> verifierFromJwks(KEYS, "unit-key").decode(refresh))
                .isInstanceOf(JwtException.class);

        String access = jwt.issueAccessToken(UUID.randomUUID(), "a@b.test", Role.SEEKER);
        assertThatThrownBy(() -> jwt.parseRefreshToken(access)).isInstanceOf(JwtException.class);
        String service = jwt.issueServiceToken("lead-service", "internal");
        assertThatThrownBy(() -> jwt.parseRefreshToken(service)).isInstanceOf(JwtException.class);
    }

    @Test
    void expiredTokensAreRejected() throws Exception {
        // JwtService will not mint an already-expired token, so sign one with the
        // same key directly. Expired beyond the validators' 60s clock-skew allowance.
        UUID userId = UUID.randomUUID();
        String refresh = signedWithCurrentKey(new JWTClaimsSet.Builder()
                .issuer("nivas").subject(userId.toString()).jwtID(UUID.randomUUID().toString())
                .claim("typ", "refresh"), Duration.ofMinutes(-2));
        assertThatThrownBy(() -> jwt.parseRefreshToken(refresh)).isInstanceOf(JwtException.class)
                .hasMessageContaining("expired");

        String access = signedWithCurrentKey(new JWTClaimsSet.Builder()
                .issuer("nivas").subject(userId.toString()).claim("email", "a@b.test").claim("role", "SEEKER")
                .claim("typ", "access"), Duration.ofMinutes(-2));
        assertThatThrownBy(() -> verifierFromJwks(KEYS, "unit-key").decode(access))
                .isInstanceOf(JwtException.class).hasMessageContaining("expired");

        // The control: the same construction, still in date, is accepted.
        String live = signedWithCurrentKey(new JWTClaimsSet.Builder()
                .issuer("nivas").subject(userId.toString()).jwtID(UUID.randomUUID().toString())
                .claim("typ", "refresh"), Duration.ofMinutes(2));
        assertThat(jwt.parseRefreshToken(live).userId()).isEqualTo(userId);
    }

    private static String signedWithCurrentKey(JWTClaimsSet.Builder claims, Duration expiresIn) throws Exception {
        Instant now = Instant.now();
        SignedJWT token = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(KEYS.current().getKeyID()).build(),
                claims.issueTime(Date.from(now.minus(Duration.ofMinutes(10))))
                        .expirationTime(Date.from(now.plus(expiresIn))).build());
        token.sign(new RSASSASigner(KEYS.current()));
        return token.serialize();
    }

    @Test
    void tokensFromAnotherKeyOrIssuerOrTamperedAreRejected() throws Exception {
        SigningKeys otherKeys = new SigningKeys(PROPS);
        JwtService impostor = new JwtService(otherKeys, PROPS);
        String forged = impostor.issueRefreshToken(UUID.randomUUID(), UUID.randomUUID());
        assertThatThrownBy(() -> jwt.parseRefreshToken(forged)).isInstanceOf(JwtException.class);
        String forgedAccess = impostor.issueAccessToken(UUID.randomUUID(), "a@b.test", Role.ADMIN);
        assertThatThrownBy(() -> verifierFromJwks(KEYS, "unit-key").decode(forgedAccess))
                .isInstanceOf(JwtException.class);

        JwtService otherIssuer = new JwtService(KEYS, new IdentityProperties("someone-else", null, "unit-key",
                List.of(), Duration.ofMinutes(15), Duration.ofDays(30), Duration.ofMinutes(5)));
        String wrongIss = otherIssuer.issueRefreshToken(UUID.randomUUID(), UUID.randomUUID());
        assertThatThrownBy(() -> jwt.parseRefreshToken(wrongIss)).isInstanceOf(JwtException.class);

        // Swap the payload for one claiming another user; the signature no longer matches.
        String genuine = jwt.issueRefreshToken(UUID.randomUUID(), UUID.randomUUID());
        String otherPayload = jwt.issueRefreshToken(UUID.randomUUID(), UUID.randomUUID()).split("\\.")[1];
        String[] parts = genuine.split("\\.");
        String tampered = parts[0] + "." + otherPayload + "." + parts[2];
        assertThatThrownBy(() -> jwt.parseRefreshToken(tampered)).isInstanceOf(JwtException.class);
    }

    // ---- service tokens ----------------------------------------------------------------------

    @Test
    void serviceTokenCarriesScopeNotRole() throws Exception {
        Jwt decoded = verifierFromJwks(KEYS, "unit-key").decode(jwt.issueServiceToken("lead-service", "internal"));

        assertThat(decoded.getSubject()).isEqualTo("lead-service");
        assertThat(decoded.getClaimAsString("scope")).isEqualTo("internal");
        assertThat(decoded.getClaimAsString("typ")).isEqualTo("service");
        assertThat(decoded.hasClaim("role")).isFalse();
        assertThat(Duration.between(decoded.getIssuedAt(), decoded.getExpiresAt())).isEqualTo(Duration.ofMinutes(5));
    }

    // ---- configured keys and rotation --------------------------------------------------------

    @Test
    void aConfiguredPkcs8KeyIsUsedAndItsPublicHalfDerived() throws Exception {
        SigningKeys configured = new SigningKeys(props(TestTokens.PRIVATE_KEY_PEM, List.of(),
                Duration.ofMinutes(15), Duration.ofDays(30)));

        assertThat(configured.currentPublicKey()).isEqualTo(TestTokens.publicKey());
        // So a token TestTokens signed verifies with identity's own decoder for that key.
        Jwt decoded = NivasJwtDecoders.forPublicKey(configured.currentPublicKey(), "nivas")
                .decode(TestTokens.user(UUID.randomUUID(), Role.SEEKER));
        assertThat(decoded.getClaimAsString("typ")).isEqualTo("access");
    }

    @Test
    void retiredKeysStayPublishedSoOldTokensVerifyDuringRotation() throws Exception {
        SigningKeys rotated = new SigningKeys(props(null, List.of(TestTokens.PUBLIC_KEY_PEM),
                Duration.ofMinutes(15), Duration.ofDays(30)));

        JWKSet published = JWKSet.parse(rotated.publicJwkSet());
        assertThat(published.getKeys()).extracting(JWK::getKeyID).containsExactly("unit-key", "unit-key-retired-0");
        assertThat(published.getKeys()).noneMatch(JWK::isPrivate);

        // A token signed with the previous key, before the switch, still verifies.
        String signedBeforeRotation = TestTokens.user(UUID.randomUUID(), Role.OWNER);
        assertThat(verifierFromJwks(rotated, "unit-key-retired-0").decode(signedBeforeRotation).getSubject())
                .isNotBlank();
        // New tokens are signed with the current key only.
        String fresh = new JwtService(rotated, PROPS).issueAccessToken(UUID.randomUUID(), "a@b.test", Role.SEEKER);
        assertThat(SignedJWT.parse(fresh).getHeader().getKeyID()).isEqualTo("unit-key");
        assertThatThrownBy(() -> verifierFromJwks(rotated, "unit-key-retired-0").decode(fresh))
                .isInstanceOf(JwtException.class);
    }

    @Test
    void anInvalidSigningKeyFailsStartupWithAClearMessage() {
        assertThatThrownBy(() -> new SigningKeys(props("-----BEGIN PRIVATE KEY-----\nbm9wZQ==\n-----END PRIVATE KEY-----",
                List.of(), Duration.ofMinutes(15), Duration.ofDays(30))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("nivas.identity.signing-key");
    }
}
