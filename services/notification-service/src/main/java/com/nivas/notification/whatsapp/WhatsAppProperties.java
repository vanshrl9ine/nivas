package com.nivas.notification.whatsapp;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * WhatsApp Cloud API configuration (BE3-20, tech-design §A5.5). Off by default
 * (DEC-04): nothing is sent and a WhatsApp code is refused with
 * {@code channel_unavailable} unless {@code NIVAS_WHATSAPP_ENABLED=true} and the
 * phone number id and token are set.
 *
 * @param enabled              {@code NIVAS_WHATSAPP_ENABLED}; anything but {@code true} is off
 * @param apiBase              {@code NIVAS_WHATSAPP_API_BASE}, the Graph API base including its version
 * @param phoneNumberId        {@code NIVAS_WHATSAPP_PHONE_NUMBER_ID}, the sending business number
 * @param token                {@code NIVAS_WHATSAPP_TOKEN}, sent as a Bearer token and nowhere else
 * @param appSecret            {@code NIVAS_WHATSAPP_APP_SECRET}, the key of the webhook's X-Hub-Signature-256
 * @param verifyToken          {@code NIVAS_WHATSAPP_VERIFY_TOKEN}, echoed check when the webhook is registered
 * @param templates            {@code NIVAS_WHATSAPP_TEMPLATES}: {@code ourTemplate=approvedName[:language]},
 *                             comma-separated, e.g. {@code otp.sign_in=nivas_sign_in_code,lead.new=nivas_new_enquiry}
 * @param language             language code of templates that do not name one
 * @param dailyCap             messages the platform sends per rolling day, all destinations together
 * @param webhookMaxBytes      {@code NIVAS_WHATSAPP_WEBHOOK_MAX_BYTES}: larger webhook bodies are 413, never read whole
 */
@ConfigurationProperties(prefix = "nivas.whatsapp")
public record WhatsAppProperties(
        Boolean enabled,
        String apiBase,
        String phoneNumberId,
        String token,
        String appSecret,
        String verifyToken,
        String templates,
        @DefaultValue("en") String language,
        @DefaultValue("2000") int dailyCap,
        @DefaultValue("5") int perDestinationHourly,
        @DefaultValue("10") int perDestinationDaily,
        @DefaultValue("1s") Duration connectTimeout,
        @DefaultValue("3s") Duration readTimeout,
        @DefaultValue("65536") int webhookMaxBytes) {

    public static final String DEFAULT_API_BASE = "https://graph.facebook.com/v21.0";

    /** An approved template: its name at Meta and its language. */
    public record ApprovedTemplate(String name, String language) {
    }

    /** Switched on and able to send: the flag, a sending number and a token. */
    public boolean active() {
        return Boolean.TRUE.equals(enabled) && !blank(phoneNumberId) && !blank(token);
    }

    /** Whether a webhook delivery could be genuine at all: WhatsApp on and an app secret to check it with. */
    public boolean acceptsWebhooks() {
        return active() && !blank(appSecret);
    }

    /** Switched on by the flag but missing what it needs to send. */
    public boolean misconfigured() {
        return Boolean.TRUE.equals(enabled) && !active();
    }

    public String apiBaseOrDefault() {
        return blank(apiBase) ? DEFAULT_API_BASE : apiBase.strip().replaceAll("/+$", "");
    }

    /** {@link #templates} as a map; blank entries and malformed pairs are skipped. */
    public Map<String, ApprovedTemplate> templateMap() {
        Map<String, ApprovedTemplate> map = new LinkedHashMap<>();
        if (blank(templates)) {
            return map;
        }
        String defaultLanguage = blank(language) ? "en" : language.strip();
        for (String pair : templates.split(",")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String ours = pair.substring(0, eq).strip();
            String theirs = pair.substring(eq + 1).strip();
            int colon = theirs.indexOf(':');
            String name = (colon < 0 ? theirs : theirs.substring(0, colon)).strip();
            String lang = colon < 0 ? defaultLanguage : theirs.substring(colon + 1).strip();
            if (!ours.isEmpty() && !name.isEmpty()) {
                map.put(ours, new ApprovedTemplate(name, lang.isEmpty() ? defaultLanguage : lang));
            }
        }
        return map;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    /** Secrets never reach a log line through this record. */
    @Override
    public String toString() {
        return "WhatsAppProperties[active=" + active() + "]";
    }
}
