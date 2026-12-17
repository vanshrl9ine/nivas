package com.nivas.verify;

import java.util.Locale;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * F-28 verified enquiries (BE3-13). Active only when {@code required} and SMS
 * counts as enabled (T-10): a real SMS provider, or the logging stand-in on a
 * local, CI or test stack. Otherwise enquiries are taken unverified, as before.
 *
 * @param required    {@code NIVAS_LEAD_OTP_REQUIRED} (default false)
 * @param smsProvider {@code NIVAS_SMS_PROVIDER}, the same variable notification-service reads
 * @param environment {@code NIVAS_ENV}
 */
@ConfigurationProperties(prefix = "nivas.lead.verify")
public record LeadVerifyProperties(boolean required, String smsProvider, String environment) {

    public boolean smsEnabled() {
        if (smsProvider != null && !smsProvider.isBlank() && !"logging".equalsIgnoreCase(smsProvider.trim())) {
            return true;
        }
        String env = environment == null ? "" : environment.trim().toLowerCase(Locale.ROOT);
        return env.isEmpty() || env.equals("local") || env.equals("ci") || env.equals("test");
    }

    /** Whether an anonymous enquiry needs a code or a verification token. */
    public boolean active() {
        return required && smsEnabled();
    }
}
