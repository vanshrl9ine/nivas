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
    @DisplayName("local with nothing configured: dev-only secrets for every purpose, HeadlessChrome a person")
    void defaults() {
        runner.withPropertyValues("NIVAS_ENV=local").run(context -> {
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
    @DisplayName("production: a required purpose with no secret refuses start-up, naming the variable (B1-W0-1)")
    void requiredPurposeMissingInProduction() {
        runner.withPropertyValues("NIVAS_ENV=production", "NIVAS_PROMOTION_TOKEN_SECRET=" + SECRET,
                "nivas.tokens.required-purposes=promo, leadverify")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).rootCause()
                            .hasMessageContaining("NIVAS_LEAD_VERIFY_SECRET").hasMessageNotContaining(SECRET);
                });
    }

    @Test
    @DisplayName("production: required purposes that are all set start; unknown purpose names are refused")
    void requiredPurposesPresentInProduction() {
        runner.withPropertyValues("NIVAS_ENV=production", "NIVAS_PROMOTION_TOKEN_SECRET=" + SECRET,
                "nivas.tokens.required-purposes=promo")
                .run(context -> assertThat(context.getBean(SignedTokens.class).purposes()).containsExactly("promo"));
        runner.withPropertyValues("NIVAS_ENV=production", "nivas.tokens.required-purposes=promotion")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    @DisplayName("production: a dev-only secret in the environment refuses start-up")
    void devSecretInProduction() {
        runner.withPropertyValues("NIVAS_ENV=production",
                "NIVAS_UNSUBSCRIBE_TOKEN_SECRET=" + SignedTokens.devSecret(SignedTokens.UNSUBSCRIBE))
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).rootCause()
                            .hasMessageContaining("NIVAS_UNSUBSCRIBE_TOKEN_SECRET");
                });
    }

    @Test
    @DisplayName("in local, ci and test required purposes are satisfied by the dev fallback")
    void requiredPurposesInDevelopment() {
        for (String env : new String[] { "local", "ci", "test" }) {
            runner.withPropertyValues("NIVAS_ENV=" + env,
                    "nivas.tokens.required-purposes=promo,unsub,smscb,leadverify")
                    .run(context -> assertThat(context.getBean(SignedTokens.class).purposes()).hasSize(4));
        }
    }

    @Test
    @DisplayName("B1-W1-10: staging or NIVAS_ENV unset with a required secret unset refuses start-up, naming it")
    void requiredPurposeMissingOutsideDevelopment() {
        runner.withPropertyValues("NIVAS_ENV=staging", "nivas.tokens.required-purposes=unsub")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("NIVAS_UNSUBSCRIBE_TOKEN_SECRET is not set")
                        .hasStackTraceContaining("NIVAS_ENV is staging"));
        // Empty overrides any NIVAS_ENV the build machine itself has (CI sets ci).
        runner.withPropertyValues("NIVAS_ENV=", "nivas.tokens.required-purposes=unsub")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("NIVAS_ENV is unset"));
        // Nothing required: it starts, with no development secrets at all.
        runner.withPropertyValues("NIVAS_ENV=")
                .run(context -> assertThat(context.getBean(SignedTokens.class).purposes()).isEmpty());
    }

    @Test
    @DisplayName("a service's own beans win")
    void overridable() {
        BotUserAgents own = new BotUserAgents(true);
        runner.withBean(BotUserAgents.class, () -> own)
                .run(context -> assertThat(context.getBean(BotUserAgents.class)).isSameAs(own));
    }
}
