package com.nivas.admin;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Who is an administrator, from configuration ({@code NIVAS_ADMIN_EMAILS}).
 *
 * <p>Optional: with no addresses configured nobody is promoted and the service
 * starts normally, in production too.
 *
 * @param emails               addresses whose accounts become ADMIN when they sign
 *                             in; comma-separated in the environment variable,
 *                             compared case-insensitively
 * @param requireVerifiedEmail whether the account must have verified its email
 *                             first. Always true in production, whatever is
 *                             configured: otherwise whoever registers an admin's
 *                             address before the admin does becomes an admin
 */
@ConfigurationProperties(prefix = "nivas.identity.admin")
public record AdminBootstrapProperties(
        @DefaultValue List<String> emails,
        @DefaultValue("true") boolean requireVerifiedEmail) {

    /** The configured addresses, trimmed and lower-cased, blanks dropped. */
    public Set<String> normalisedEmails() {
        return emails == null ? Set.of() : emails.stream()
                .filter(Objects::nonNull)
                .map(email -> email.trim().toLowerCase(Locale.ROOT))
                .filter(email -> !email.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }
}
