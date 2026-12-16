package com.nivas.auth.jwt;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nivas.config.IdentityProperties;

/**
 * The key pair tokens are signed with, and the public half every other service
 * verifies against.
 *
 * <p>Asymmetric on purpose. With the monolith's shared HMAC secret, anything that
 * could verify a token could also mint one; with ten services that is ten places
 * a leaked config file becomes "sign in as anyone". Now only this service holds
 * the private key, and the rest fetch the public key from
 * {@code /.well-known/jwks.json}.
 */
@Component
public class SigningKeys {

    private static final Logger log = LoggerFactory.getLogger(SigningKeys.class);

    private final RSAKey current;
    private final JWKSet publicSet;

    public SigningKeys(IdentityProperties properties) {
        KeyPair pair = properties.signingKey() == null || properties.signingKey().isBlank()
                ? generate()
                : load(properties.signingKey());

        this.current = new RSAKey.Builder((RSAPublicKey) pair.getPublic())
                .privateKey((RSAPrivateKey) pair.getPrivate())
                .keyID(properties.keyId())
                .keyUse(KeyUse.SIGNATURE)
                .algorithm(JWSAlgorithm.RS256)
                .build();

        List<com.nimbusds.jose.jwk.JWK> published = new ArrayList<>();
        published.add(current.toPublicJWK());
        int index = 0;
        for (String pem : properties.retiredPublicKeys()) {
            published.add(new RSAKey.Builder(parsePublic(pem))
                    .keyID(properties.keyId() + "-retired-" + index++)
                    .keyUse(KeyUse.SIGNATURE)
                    .algorithm(JWSAlgorithm.RS256)
                    .build());
        }
        this.publicSet = new JWKSet(published);
    }

    public RSAKey current() {
        return current;
    }

    public RSAPublicKey currentPublicKey() {
        try {
            return current.toRSAPublicKey();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** The public keys only — never the private one, whatever toJSONObject's defaults become. */
    public Map<String, Object> publicJwkSet() {
        return publicSet.toPublicJWKSet().toJSONObject();
    }

    private static KeyPair generate() {
        log.warn("No nivas.identity.signing-key configured; generated an ephemeral signing key. "
                + "Tokens will not survive a restart and multiple instances will reject each other's tokens. "
                + "Configure a key for anything but local development.");
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static KeyPair load(String pem) {
        try {
            KeyFactory factory = KeyFactory.getInstance("RSA");
            RSAPrivateCrtKey privateKey = (RSAPrivateCrtKey) factory.generatePrivate(
                    new PKCS8EncodedKeySpec(der(pem)));
            RSAPublicKey publicKey = (RSAPublicKey) factory.generatePublic(
                    new RSAPublicKeySpec(privateKey.getModulus(), privateKey.getPublicExponent()));
            return new KeyPair(publicKey, privateKey);
        } catch (Exception ex) {
            throw new IllegalStateException("nivas.identity.signing-key is not a PKCS#8 RSA private key", ex);
        }
    }

    private static RSAPublicKey parsePublic(String pem) {
        try {
            return (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(der(pem)));
        } catch (Exception ex) {
            throw new IllegalStateException("A retired public key is not valid PEM", ex);
        }
    }

    private static byte[] der(String pem) {
        String base64 = pem.replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
        return Base64.getDecoder().decode(base64.getBytes(StandardCharsets.US_ASCII));
    }
}
