package com.nivas.notification.email;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Email settings (tech-design A5.1, backlog §3.18). SMTP host and credentials
 * are {@code spring.mail.*}; these are what the messages say.
 *
 * @param provider      {@code logging} (default) or {@code smtp}
 * @param from          the address in {@code From: Nivas <…>}; its domain names the Message-ID
 * @param replyTo       optional Reply-To
 * @param siteUrl       the web's public origin; every link in an email starts with it
 * @param postalAddress shown in every footer; required in production (BE1-08)
 * @param apiBaseUrl    public API origin for one-click unsubscribe; empty leaves the API links out
 */
@ConfigurationProperties(prefix = "nivas.email")
public record EmailProperties(
        @DefaultValue("logging") String provider,
        @DefaultValue("no-reply@nivas.example") String from,
        String replyTo,
        @DefaultValue("http://localhost:3000") String siteUrl,
        String postalAddress,
        String apiBaseUrl) {

    public static final String SMTP = "smtp";

    public boolean smtp() {
        return provider != null && SMTP.equalsIgnoreCase(provider.trim());
    }

    /** The site origin without a trailing slash. */
    public String site() {
        return trimSlash(siteUrl == null || siteUrl.isBlank() ? "http://localhost:3000" : siteUrl.trim());
    }

    /** The API origin without a trailing slash, or null. */
    public String api() {
        return apiBaseUrl == null || apiBaseUrl.isBlank() ? null : trimSlash(apiBaseUrl.trim());
    }

    public String fromDomain() {
        int at = from == null ? -1 : from.lastIndexOf('@');
        return at < 0 ? "nivas.example" : from.substring(at + 1).trim();
    }

    private static String trimSlash(String value) {
        return value.replaceAll("/+$", "");
    }
}
