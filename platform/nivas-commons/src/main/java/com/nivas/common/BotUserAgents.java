package com.nivas.common;

import java.util.List;
import java.util.Locale;

/**
 * Tells crawlers, link previewers and test robots apart from people, so they are
 * not counted as listing views, promotion impressions or clicks.
 *
 * <p>The list is the launch list agreed for counting (backlog T-03): named
 * crawlers and previewers plus the generic substrings {@code bot},
 * {@code crawler}, {@code spider} and {@code preview}, matched
 * case-insensitively anywhere in the user agent. {@code HeadlessChrome} counts
 * as a bot only in production ({@code NIVAS_ENV=production}): outside it, the
 * team's own browser tests use headless Chrome and must be counted like people.
 *
 * <p>A missing or blank user agent is treated as a bot. Every browser sends one;
 * scripts and some mail link scanners do not, and a paid count must never be
 * inflated by them.
 *
 * <p>Services get one from {@code NivasTokensAutoConfiguration}; it is immutable
 * and thread-safe.
 */
public final class BotUserAgents {

    /** Matched case-insensitively as substrings, in every environment. */
    public static final List<String> TOKENS = List.of(
            "googlebot", "bingbot", "adsbot-google", "facebookexternalhit", "whatsapp", "slurp",
            "duckduckbot", "yandexbot", "applebot", "lighthouse",
            "bot", "crawler", "spider", "preview");

    /** Matched only in production. */
    public static final String HEADLESS_CHROME = "headlesschrome";

    private final boolean production;

    /** @param production whether {@code NIVAS_ENV} is {@code production} */
    public BotUserAgents(boolean production) {
        this.production = production;
    }

    /** From the value of {@code NIVAS_ENV}; anything other than {@code production} (or unset) is not production. */
    public static BotUserAgents forEnvironment(String nivasEnv) {
        return new BotUserAgents(nivasEnv != null && "production".equalsIgnoreCase(nivasEnv.trim()));
    }

    /** Whether a request with this {@code User-Agent} must not be counted. */
    public boolean isBot(String userAgent) {
        if (userAgent == null || userAgent.isBlank()) {
            return true;
        }
        String ua = userAgent.toLowerCase(Locale.ROOT);
        for (String token : TOKENS) {
            if (ua.contains(token)) {
                return true;
            }
        }
        return production && ua.contains(HEADLESS_CHROME);
    }

    public boolean production() {
        return production;
    }
}
