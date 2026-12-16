package com.nivas.platform;

import java.time.Clock;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

import com.nivas.common.BotUserAgents;
import com.nivas.common.NivasEnvironment;
import com.nivas.common.SignedTokens;

/**
 * The shared {@link SignedTokens} and {@link BotUserAgents}, built from the
 * environment, for every service that wants to inject them.
 *
 * <ul>
 *   <li>Token secrets come from {@code NIVAS_PROMOTION_TOKEN_SECRET},
 *       {@code NIVAS_UNSUBSCRIBE_TOKEN_SECRET}, {@code NIVAS_SMS_CALLBACK_SECRET}
 *       and {@code NIVAS_LEAD_VERIFY_SECRET}, each with an optional
 *       {@code …_PREVIOUS} during rotation. Only when {@code NIVAS_ENV} is
 *       {@code local}, {@code ci} or {@code test} do unset ones fall back to
 *       {@code dev-only} secrets. Anywhere else (staging, production, or
 *       {@code NIVAS_ENV} unset) an unset purpose is left out (fails closed)
 *       and a development value refuses start-up
 *       ({@link SignedTokens#fromEnvironment}; B1-W1-10).</li>
 *   <li>{@code nivas.tokens.required-purposes} (comma list, default empty)
 *       names the purposes a service cannot work without; outside the
 *       development environments a listed purpose with no secret refuses
 *       start-up, naming the variable.</li>
 *   <li>The bot list counts {@code HeadlessChrome} only when
 *       {@code NIVAS_ENV=production}.</li>
 * </ul>
 *
 * A service may declare its own bean of either type to replace these.
 */
@AutoConfiguration
public class NivasTokensAutoConfiguration {

    /** Comma list of token purposes a service needs; checked in production only. */
    public static final String REQUIRED_PURPOSES = "nivas.tokens.required-purposes";

    @Bean
    @ConditionalOnMissingBean
    SignedTokens signedTokens(Environment environment, ObjectProvider<Clock> clock) {
        SignedTokens tokens = SignedTokens.fromEnvironment(environment::getProperty,
                clock.getIfUnique(Clock::systemUTC));
        String nivasEnv = environment.getProperty(NivasEnvironment.VARIABLE);
        if (!NivasEnvironment.isDevelopment(nivasEnv)) {
            String[] required = environment.getProperty(REQUIRED_PURPOSES, String[].class, new String[0]);
            for (String raw : required) {
                String purpose = raw.trim();
                if (purpose.isEmpty()) {
                    continue;
                }
                String variable = SignedTokens.SECRET_ENV.get(purpose);
                if (variable == null) {
                    throw new IllegalStateException(REQUIRED_PURPOSES + " names an unknown token purpose '"
                            + purpose + "'; known: " + SignedTokens.SECRET_ENV.keySet());
                }
                if (!tokens.purposes().contains(purpose)) {
                    throw new IllegalStateException(variable + " is not set; this service needs the '" + purpose
                            + "' token secret. Development secrets are only used when NIVAS_ENV is local, ci or "
                            + "test (NIVAS_ENV is " + NivasEnvironment.describe(nivasEnv) + ")");
                }
            }
        }
        return tokens;
    }

    @Bean
    @ConditionalOnMissingBean
    BotUserAgents botUserAgents(Environment environment) {
        return BotUserAgents.forEnvironment(environment.getProperty(NivasEnvironment.VARIABLE));
    }
}
