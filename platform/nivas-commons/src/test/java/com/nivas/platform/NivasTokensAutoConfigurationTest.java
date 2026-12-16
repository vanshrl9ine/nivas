package com.nivas.platform;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import com.nivas.common.BotUserAgents;
import com.nivas.common.SignedTokens;

class NivasTokensAutoConfigurationTest {

    private static final String SECRET = "a-test-secret-that-is-long-enough-0001";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(NivasTokensAutoConfiguration.class));

    @Test
    @DisplayName("with nothing configured: dev-only secrets for every purpose, HeadlessChrome counted as a person")
    void defaults() {
        runner.run(context -> {
            SignedTokens tokens = context.getBean(SignedTokens.class);
            assertThat(tokens.purposes()).containsExactlyInAnyOrder("promo", "unsub", "smscb", "leadverify");
            String token = SignedTokens.withDevSecrets(Clock.systemUTC())
                    .sign(SignedTokens.PROMO, Map.of(), Duration.ofMinutes(1));
            assertThat(tokens.verify(SignedTokens.PROMO, token)).isPresent();

            assertThat(context.getBean(BotUserAgents.class).production()).isFalse();
        });
    }

    @Test
    @DisplayName("secrets, rotation and NIVAS_ENV come from the environment; a Clock bean is used")
    void configured() {
        Instant fixed = Instant.parse("2026-12-16T10:00:00Z");
        runner.withPropertyValues("NIVAS_PROMOTION_TOKEN_SECRET=" + SECRET, "NIVAS_ENV=production")
                .withBean(Clock.class, () -> Clock.fixed(fixed, ZoneOffset.UTC))
                .run(context -> {
                    SignedTokens tokens = context.getBean(SignedTokens.class);
                    String token = tokens.sign(SignedTokens.PROMO, Map.of("l", "x"), Duration.ofMinutes(1));

                    SignedTokens expected = new SignedTokens(Map.of(SignedTokens.PROMO,
                            new SignedTokens.PurposeSecrets(SECRET, null)), Clock.fixed(fixed, ZoneOffset.UTC));
                    Map<String, Object> payload = expected.verify(SignedTokens.PROMO, token).orElseThrow();
                    assertThat(((Number) payload.get("iat")).longValue()).isEqualTo(fixed.getEpochSecond());

                    assertThat(context.getBean(BotUserAgents.class).production()).isTrue();
                });
    }

    @Test
    @DisplayName("a service's own beans win")
    void overridable() {
        BotUserAgents own = new BotUserAgents(true);
        runner.withBean(BotUserAgents.class, () -> own)
                .run(context -> assertThat(context.getBean(BotUserAgents.class)).isSameAs(own));
    }
}
