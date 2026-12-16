package com.nivas.notification.template;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.util.HtmlUtils;

import com.nivas.notification.NotificationChannel;

/**
 * The wording of every message the platform sends.
 *
 * <p>Kept here rather than in the producers so that "how do we phrase the OTP
 * SMS" is one edit in one service, and so every message can be audited in one
 * place. A Java map rather than classpath files because there are a handful of
 * short templates, and a typo in a map key fails a unit test, not a send.
 *
 * <p>Placeholders are {@code {{name}}}. A missing parameter renders as empty
 * rather than as a literal "{{name}}" in front of a user. A count's noun is
 * {@code {{count|home|homes}}}: the singular when the parameter is 1, otherwise
 * the plural.
 */
@Component
public class TemplateRegistry {

    private static final Logger log = LoggerFactory.getLogger(TemplateRegistry.class);

    private static final Pattern PLACEHOLDER = Pattern
            .compile("\\{\\{\\s*([A-Za-z0-9_.-]+)\\s*(?:\\|([^|{}]*)\\|([^|{}]*))?}}");

    /** The parameter that, when present, becomes the message's link. */
    static final String LINK_PARAM = "url";

    record Template(String title, String body) {
    }

    /**
     * Generic text for a template this service does not know. Deliberately
     * says nothing specific: rendering a stranger's parameters blindly could
     * put anything — including a secret — in front of the recipient.
     */
    static final Template FALLBACK = new Template(
            "An update from Nivas",
            "You have a new update on Nivas. Open the app to see it.");

    private static final String OTP_WARNING = " Do not share it with anyone; Nivas will never ask for it.";

    static final Map<String, Template> TEMPLATES = Map.ofEntries(
            Map.entry("otp.sign_in", new Template(
                    "Your Nivas sign-in code",
                    "{{code}} is your Nivas sign-in code. It expires in {{expiresInMinutes}} minutes."
                            + OTP_WARNING)),
            Map.entry("auth.password_reset_email", new Template(
                    "Reset your Nivas password",
                    "Someone asked to reset the password of your Nivas account. If it was you, open this link "
                            + "within {{expiresInMinutes}} minutes to choose a new password: {{url}} "
                            + "If it was not you, ignore this email; your password stays as it is.")),
            Map.entry("auth.password_reset_sms", new Template(
                    "Your Nivas password reset code",
                    "{{code}} is your Nivas password reset code. It expires in {{expiresInMinutes}} minutes. "
                            + "If you did not ask for it, ignore this message.")),
            // Older id for otp.sign_in, still sent by producers built before it was renamed.
            Map.entry("otp.login", new Template(
                    "Your Nivas sign-in code",
                    "{{code}} is your Nivas sign-in code. It expires in {{expiresInMinutes}} minutes."
                            + OTP_WARNING)),
            Map.entry("otp.verify_phone", new Template(
                    "Confirm your phone number",
                    "{{code}} is your code to confirm this number on Nivas. It expires in {{expiresInMinutes}} minutes."
                            + OTP_WARNING)),
            Map.entry("otp.lead_contact", new Template(
                    "Confirm your number to contact the seller",
                    "{{code}} is your Nivas code to contact the seller. It expires in {{expiresInMinutes}} minutes."
                            + OTP_WARNING)),
            Map.entry("lead.new", new Template(
                    "New enquiry for {{listingTitle}}",
                    "Someone is interested in your listing \"{{listingTitle}}\" in {{city}}. "
                            + "Sellers who reply within an hour are far more likely to close. "
                            + "Open your leads to respond.")),
            Map.entry("lead.contact_revealed", new Template(
                    "A buyer viewed your number for {{listingTitle}}",
                    "A signed-in buyer with a verified phone viewed your number for \"{{listingTitle}}\" "
                            + "in {{city}}. Expect a call; the enquiry is in your leads.")),
            Map.entry("lead.follow-up", new Template(
                    "Follow up: {{listingTitle}}",
                    "Reminder to follow up on the enquiry for \"{{listingTitle}}\". {{note}}")),
            Map.entry("saved-search.alert", new Template(
                    "{{matchCount}} new {{matchCount|home|homes}} for \"{{savedSearchName}}\"",
                    "{{matchCount}} new {{matchCount|listing matches|listings match}} your saved search "
                            + "\"{{savedSearchName}}\". "
                            + "Have a look before someone else does.")),
            Map.entry("billing.receipt", new Template(
                    "Receipt: {{packageName}}",
                    "Thank you for your payment of {{currency}} {{amount}} for {{packageName}}. "
                            + "Order reference: {{orderId}}. Keep this message for your records.")),
            Map.entry("billing.refund", new Template(
                    "Refund: {{packageName}}",
                    "We could not deliver {{packageName}}: {{reason}}. "
                            + "Your payment of {{currency}} {{amount}} is being refunded in full and should "
                            + "reach you within 5–7 working days. Order reference: {{orderId}}.")),
            Map.entry("listing.expiring", new Template(
                    "\"{{listingTitle}}\" expires on {{expiresOn}}",
                    "Your listing \"{{listingTitle}}\" in {{city}} stops being shown in search on {{expiresOn}}. "
                            + "If it is still available, Refresh it to keep it live.")),
            Map.entry("listing.expired", new Template(
                    "\"{{listingTitle}}\" has expired",
                    "Your listing \"{{listingTitle}}\" in {{city}} is no longer shown in search. "
                            + "If it is still available, Repost it in one step, with its details and photos intact.")));

    public boolean knows(String templateId) {
        return templateId != null && TEMPLATES.containsKey(templateId);
    }

    public RenderedMessage render(String templateId, Map<String, String> params, NotificationChannel channel) {
        Map<String, String> values = params == null ? Map.of() : params;
        Template template = templateId == null ? null : TEMPLATES.get(templateId);
        boolean fallback = template == null;
        if (fallback) {
            log.warn("Unknown notification template {}; sending generic text", templateId);
            template = FALLBACK;
        }

        // The title is an email subject: a header, not HTML. It is never
        // escaped, but line breaks are stripped so a parameter cannot inject
        // extra headers.
        String title = substitute(template.title(), values, false).replaceAll("[\\r\\n]+", " ").strip();
        String body = substitute(template.body(), values, channel == NotificationChannel.EMAIL).strip();
        String link = values.get(LINK_PARAM);
        return new RenderedMessage(title, body, link, fallback);
    }

    /**
     * Replaces placeholders. For HTML bodies the substituted values are
     * escaped — the template text is ours and trusted, the values come from
     * users (listing titles, search names) and are not.
     */
    static String substitute(String text, Map<String, String> values, boolean html) {
        Matcher matcher = PLACEHOLDER.matcher(text);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String value = values.getOrDefault(matcher.group(1), "");
            if (value == null) {
                value = "";
            }
            if (matcher.group(2) != null) {
                // Template text, not a user's value: nothing to escape.
                matcher.appendReplacement(out, Matcher.quoteReplacement(
                        "1".equals(value.strip()) ? matcher.group(2) : matcher.group(3)));
                continue;
            }
            if (html) {
                value = HtmlUtils.htmlEscape(value);
            }
            matcher.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    /** Templates whose parameters are secrets and must not outlive the delivery. */
    public static boolean isSensitive(String templateId) {
        return templateId != null && (templateId.startsWith("otp.") || templateId.startsWith("auth.password_reset"));
    }
}
