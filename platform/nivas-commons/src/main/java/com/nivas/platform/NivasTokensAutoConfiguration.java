package com.nivas.platform;

import java.time.Clock;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

import com.nivas.common.BotUserAgents;
import com.nivas.common.SignedTokens;

/**
 * The shared {@link SignedTokens} and {@link BotUserAgents}, built from the
 * environment, for every service that wants to inject them.
 *
 * <ul>
 *   <li>Token secrets come from {@code NIVAS_PROMOTION_TOKEN_SECRET},
 *       {@code NIVAS_UNSUBSCRIBE_TOKEN_SECRET}, {@code NIVAS_SMS_CALLBACK_SECRET}
 *       and {@code NIVAS_LEAD_VERIFY_SECRET}, each with an optional
 *       {@code …_PREVIOUS} during rotation; unset ones fall back to
 *       {@code dev-only} secrets, which the production guard refuses.</li>
 *   <li>The bot list counts {@code HeadlessChrome} only when
 *       {@code NIVAS_ENV=production}.</li>
 * </ul>
 *
 * A service may declare its own bean of either type to replace these.
 */
@AutoConfiguration
public class NivasTokensAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    SignedTokens signedTokens(Environment environment, ObjectProvider<Clock> clock) {
        return SignedTokens.fromEnvironment(environment::getProperty, clock.getIfUnique(Clock::systemUTC));
    }

    @Bean
    @ConditionalOnMissingBean
    BotUserAgents botUserAgents(Environment environment) {
        return BotUserAgents.forEnvironment(environment.getProperty("NIVAS_ENV"));
    }
}
