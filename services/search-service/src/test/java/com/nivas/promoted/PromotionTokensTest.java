package com.nivas.promoted;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.nivas.common.SignedTokens;

/** How long each channel's promotion token stays countable (§A4.7, DEC-41). */
class PromotionTokensTest {

    private static final Instant NOW = Instant.parse("2026-12-16T10:00:00Z");

    private final SignedTokens signed = SignedTokens.withDevSecrets(Clock.fixed(NOW, ZoneOffset.UTC));
    private final PromotionTokens tokens = new PromotionTokens(signed);

    @Test
    void aWebTokenLastsADay() {
        assertThat(lifetime(PromotionTokens.Channel.WEB)).isEqualTo(Duration.ofHours(24));
    }

    @Test
    void anEmailTokenLastsThirtyDays() {
        assertThat(lifetime(PromotionTokens.Channel.EMAIL)).isEqualTo(Duration.ofDays(30));
    }

    /**
     * DEC-41, a contract deviation awaiting the tech director's ruling (§A4.7
     * says 24 h). Kept apart so a contrary ruling changes only this test.
     */
    @Test
    void anInAppTokenLastsAsLongAsTheEmails() {
        assertThat(lifetime(PromotionTokens.Channel.INAPP)).isEqualTo(Duration.ofDays(30));
    }

    @Test
    void theTokenCarriesTheCardAndNothingAboutAnyone() {
        UUID placement = UUID.randomUUID();
        UUID listing = UUID.randomUUID();
        Map<String, Object> payload = signed.verify(SignedTokens.PROMO,
                tokens.sign(placement, "SEARCH_TOP", listing, "bengaluru", 2, PromotionTokens.Channel.WEB))
                .orElseThrow();
        assertThat(payload).containsOnlyKeys("u", "p", "s", "l", "k", "n", "c", "iat", "exp");
        assertThat(payload).containsEntry("p", placement.toString()).containsEntry("l", listing.toString())
                .containsEntry("s", "SEARCH_TOP").containsEntry("k", "bengaluru").containsEntry("c", "WEB");
        assertThat(((Number) payload.get("n")).intValue()).isEqualTo(2);
    }

    private Duration lifetime(PromotionTokens.Channel channel) {
        Map<String, Object> payload = signed.verify(SignedTokens.PROMO,
                tokens.sign(UUID.randomUUID(), "SEARCH_TOP", UUID.randomUUID(), "", 0, channel)).orElseThrow();
        long iat = ((Number) payload.get("iat")).longValue();
        long exp = ((Number) payload.get("exp")).longValue();
        return Duration.ofSeconds(exp - iat);
    }
}
