package com.nivas.notification.sms;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * SMS configuration (tech-design §A5.2, backlog §3.18). Everything is optional;
 * the defaults send nothing anywhere.
 *
 * @param environment          {@code NIVAS_ENV}; decides whether the logging provider counts as enabled
 * @param provider             {@code logging} (default) or {@code exotel}
 * @param dltTemplateIds       {@code templateId=dltTemplateId} pairs, comma-separated
 * @param dailyCap             SMS the platform sends per rolling day, all destinations together
 * @param callbackBaseUrl      public API base for delivery-status callbacks; empty means none requested
 * @param connectTimeout       to the provider
 * @param readTimeout          to the provider
 * @param retryBackoff         wait before the one retry of a failed send
 * @param sendBudget           the most a synchronous send (OTP) may take, retry included; it must
 *                             stay under otp-service's 6 s timeout
 */
@ConfigurationProperties(prefix = "nivas.sms")
public record SmsProperties(
        String environment,
        @DefaultValue("logging") String provider,
        @DefaultValue("https://api.exotel.com") String baseUrl,
        String accountSid,
        String apiKey,
        String apiToken,
        String senderId,
        String dltEntityId,
        String dltTemplateIds,
        @DefaultValue("2000") int dailyCap,
        @DefaultValue("5") int perDestinationHourly,
        @DefaultValue("10") int perDestinationDaily,
        String callbackBaseUrl,
        @DefaultValue("1s") Duration connectTimeout,
        @DefaultValue("1500ms") Duration readTimeout,
        @DefaultValue("2s") Duration retryBackoff,
        @DefaultValue("5s") Duration sendBudget) {

    public static final String LOGGING = "logging";
    public static final String EXOTEL = "exotel";

    public boolean loggingProvider() {
        return provider == null || provider.isBlank() || LOGGING.equalsIgnoreCase(provider.trim());
    }

    /**
     * Whether SMS counts as enabled (T-10): a real provider always does; the
     * logging stand-in only on local, CI and test stacks (or with NIVAS_ENV
     * unset, which is how every developer and CI machine runs). On staging and
     * production the logging provider counts as disabled, so a phone code is
     * refused with 503 instead of pretending to have been sent.
     */
    public boolean enabled() {
        if (!loggingProvider()) {
            return true;
        }
        String env = environment == null ? "" : environment.trim().toLowerCase(Locale.ROOT);
        return env.isEmpty() || env.equals("local") || env.equals("ci") || env.equals("test");
    }

    /** Whether NIVAS_ENV (nivas.env) was given at all. */
    public boolean environmentSet() {
        return environment != null && !environment.isBlank();
    }

    /** {@link #dltTemplateIds} as a map; blank entries and malformed pairs are skipped. */
    public Map<String, String> dltTemplateIdMap() {
        Map<String, String> ids = new LinkedHashMap<>();
        if (dltTemplateIds == null || dltTemplateIds.isBlank()) {
            return ids;
        }
        for (String pair : dltTemplateIds.split(",")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String template = pair.substring(0, eq).trim();
            String id = pair.substring(eq + 1).trim();
            if (!template.isEmpty() && !id.isEmpty()) {
                ids.put(template, id);
            }
        }
        return ids;
    }

    /** Secrets never reach a log line through this record. */
    @Override
    public String toString() {
        return "SmsProperties[provider=" + provider + ", environment=" + environment + "]";
    }
}
