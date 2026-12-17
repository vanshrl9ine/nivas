package com.nivas.common;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class BotUserAgentsTest {

    private static final String DESKTOP_CHROME = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final String MOBILE_SAFARI = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_1 like Mac OS X) "
            + "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.1 Mobile/15E148 Safari/604.1";
    private static final String ANDROID_CHROME = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";
    private static final String HEADLESS = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) HeadlessChrome/131.0.0.0 Safari/537.36";

    private final BotUserAgents local = BotUserAgents.forEnvironment("local");
    private final BotUserAgents production = BotUserAgents.forEnvironment("production");

    @ParameterizedTest(name = "{0}")
    @DisplayName("every T-03 entry, and real crawler strings, are bots everywhere")
    @ValueSource(strings = {
            "Googlebot",
            "Googlebot/2.1",
            "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)",
            "Mozilla/5.0 (Linux; Android 6.0.1; Nexus 5X Build/MMB29P) AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/131.0.0.0 Mobile Safari/537.36 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)",
            "bingbot",
            "Mozilla/5.0 (compatible; bingbot/2.0; +http://www.bing.com/bingbot.htm)",
            "AdsBot-Google (+http://www.google.com/adsbot.html)",
            "facebookexternalhit/1.1 (+http://www.facebook.com/externalhit_uatext.php)",
            "WhatsApp/2.0",
            "WhatsApp/2.23.20.0 A",
            "Mozilla/5.0 (compatible; Yahoo! Slurp; http://help.yahoo.com/help/us/ysearch/slurp)",
            "DuckDuckBot/1.1; (+http://duckduckgo.com/duckduckbot.html)",
            "Mozilla/5.0 (compatible; YandexBot/3.0; +http://yandex.com/bots)",
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_5) AppleWebKit/605.1.15 (KHTML, like Gecko) "
                    + "Version/13.1.1 Safari/605.1.15 (Applebot/0.1; +http://www.apple.com/go/applebot)",
            "Mozilla/5.0 (Linux; Android 11; moto g power (2022)) AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/131.0.0.0 Mobile Safari/537.36 Chrome-Lighthouse",
            "Slackbot-LinkExpanding 1.0 (+https://api.slack.com/robots)",
            "SomeCrawler/1.0",
            "MegaSpider",
            "Google Web Preview",
            "TELEGRAMBOT (like TwitterBot)" })
    void bots(String userAgent) {
        assertThat(local.isBot(userAgent)).isTrue();
        assertThat(production.isBot(userAgent)).isTrue();
    }

    @Test
    @DisplayName("people are not bots: desktop Chrome, mobile Safari, Android Chrome")
    void people() {
        for (String ua : new String[] { DESKTOP_CHROME, MOBILE_SAFARI, ANDROID_CHROME }) {
            assertThat(local.isBot(ua)).as(ua).isFalse();
            assertThat(production.isBot(ua)).as(ua).isFalse();
        }
    }

    @Test
    @DisplayName("HeadlessChrome is a bot only in production")
    void headlessChrome() {
        assertThat(local.isBot(HEADLESS)).isFalse();
        assertThat(BotUserAgents.forEnvironment(null).isBot(HEADLESS)).isFalse();
        assertThat(BotUserAgents.forEnvironment("staging").isBot(HEADLESS)).isFalse();
        assertThat(production.isBot(HEADLESS)).isTrue();
        assertThat(BotUserAgents.forEnvironment(" Production ").isBot(HEADLESS)).isTrue();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { "   " })
    @DisplayName("no user agent at all is not counted")
    void missing(String userAgent) {
        assertThat(local.isBot(userAgent)).isTrue();
    }
}
