package com.nivas.analytics.promotion;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.nivas.common.SignedTokens;

/**
 * Reads the {@code promo} tokens search-service signs (§A4.7). A token that is
 * forged, expired, of another purpose or missing a claim is simply not
 * readable; callers turn that into {@code 400 invalid_token}.
 */
@Component
public class PromotionTokenReader {

    static final Set<String> CHANNELS = Set.of("WEB", "INAPP", "EMAIL");

    /** What a promo token says: which placement, listing and slot, on which channel, issued when. */
    public record PromoClaims(UUID placementId, String surface, UUID listingId, String scopeKey, int position,
            String channel, Instant issuedAt) {
    }

    private final SignedTokens tokens;

    public PromotionTokenReader(SignedTokens tokens) {
        this.tokens = tokens;
    }

    public Optional<PromoClaims> read(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        return tokens.verify(SignedTokens.PROMO, token).flatMap(PromotionTokenReader::claims);
    }

    private static Optional<PromoClaims> claims(Map<String, Object> payload) {
        try {
            String channel = (String) payload.get("c");
            Object position = payload.get("n");
            Object issued = payload.get("iat");
            if (!CHANNELS.contains(channel) || !(position instanceof Number n) || !(issued instanceof Number iat)
                    || !(payload.get("s") instanceof String surface) || surface.isBlank()) {
                return Optional.empty();
            }
            Object scope = payload.get("k");
            return Optional.of(new PromoClaims(UUID.fromString((String) payload.get("p")), surface,
                    UUID.fromString((String) payload.get("l")), scope instanceof String s ? s : "", n.intValue(),
                    channel, Instant.ofEpochSecond(iat.longValue())));
        } catch (ClassCastException | IllegalArgumentException | NullPointerException ex) {
            return Optional.empty();
        }
    }

    /** SHA-256 of the token: how a click is remembered without keeping the token itself. */
    public static String hash(String token) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is required", ex);
        }
    }
}
