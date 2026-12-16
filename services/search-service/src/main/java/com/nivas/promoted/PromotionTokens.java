package com.nivas.promoted;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.nivas.common.SignedTokens;

/**
 * Signs the {@code promo} token that comes with every paid card (§A4.7):
 * {@code {"u":"promo","p":placementId,"s":surface,"l":listingId,"k":scopeKey,"n":position,"c":channel,"iat","exp"}}.
 *
 * <p>It carries no seller id and nothing about the viewer: the same token is
 * served to everyone who sees the same response, and it is what analytics
 * counts an impression, a click or a lead against (BE2-16).
 */
@Component
public class PromotionTokens {

    /** Where the card is shown; decides how long its token stays countable. */
    public enum Channel {
        /** Pages: longer than any CDN or ISR lifetime. */
        WEB(SignedTokens.PROMO_WEB_TTL),
        /**
         * The in-app notification of an alert: kept as long as the email's.
         * DEC-41, a contract deviation awaiting the tech director's ruling
         * (§A4.7 says 24 h): if it goes the other way, this line becomes
         * {@code SignedTokens.PROMO_WEB_TTL} and {@code PromotionTokensTest} follows.
         */
        INAPP(SignedTokens.PROMO_EMAIL_TTL),
        /** Alert emails are opened days later. */
        EMAIL(SignedTokens.PROMO_EMAIL_TTL);

        private final Duration ttl;

        Channel(Duration ttl) {
            this.ttl = ttl;
        }

        public Duration ttl() {
            return ttl;
        }
    }

    private final SignedTokens tokens;

    public PromotionTokens(SignedTokens tokens) {
        this.tokens = tokens;
    }

    public String sign(UUID placementId, String surface, UUID listingId, String scopeKey, int position,
            Channel channel) {
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("p", placementId.toString());
        claims.put("s", surface);
        claims.put("l", listingId.toString());
        claims.put("k", scopeKey == null ? "" : scopeKey);
        claims.put("n", position);
        claims.put("c", channel.name());
        return tokens.sign(SignedTokens.PROMO, claims, channel.ttl());
    }
}
