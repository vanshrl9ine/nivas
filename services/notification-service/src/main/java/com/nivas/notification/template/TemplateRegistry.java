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

    /** Templates that never link, whatever {@code url} they are sent. */
    static final java.util.Set<String> NO_LINK = java.util.Set.of("moderation.report_outcome");

    record Template(String title, String body, NotificationCategory category) {

        Template(String title, String body) {
            this(title, body, NotificationCategory.TRANSACTIONAL);
        }
    }

    private static final NotificationCategory SECURITY = NotificationCategory.SECURITY;
    private static final NotificationCategory ALERTS = NotificationCategory.ALERTS;
    private static final NotificationCategory LISTING_UPDATES = NotificationCategory.LISTING_UPDATES;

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
                    "{{leadName}} is interested in your listing \"{{listingTitle}}\" in {{city}}. "
                            + "Sellers who reply within an hour are far more likely to close. "
                            + "Open your leads to respond.")),
            Map.entry("lead.contact_revealed", new Template(
                    "A buyer viewed your number for {{listingTitle}}",
                    "{{leadName}}, a signed-in buyer with a verified phone, viewed your number for "
                            + "\"{{listingTitle}}\" in {{city}}. Expect a call; the enquiry is in your leads.")),
            Map.entry("lead.follow-up", new Template(
                    "Follow up: {{listingTitle}}",
                    "Reminder to follow up on the enquiry for \"{{listingTitle}}\". {{note}}")),
            Map.entry("saved-search.alert", new Template(
                    "{{matchCount}} new {{matchCount|home|homes}} for \"{{savedSearchName}}\"",
                    "{{matchCount}} new {{matchCount|listing matches|listings match}} your saved search "
                            + "\"{{savedSearchName}}\". "
                            + "Have a look before someone else does.", ALERTS)),
            // PM-SELLER-06: {{paymentAmount}} and {{receiptReference}} are derived in render().
            Map.entry("billing.receipt", new Template(
                    "Receipt: {{packageName}}",
                    "Thank you for your payment{{paymentAmount}} for {{packageName}}. "
                            + "Reference: {{receiptReference}}. Keep this message for your records.")),
            Map.entry("listing.expiring", new Template(
                    "\"{{listingTitle}}\" expires on {{expiresOn}}",
                    "Your listing \"{{listingTitle}}\" in {{city}} stops being shown in search on {{expiresOn}}. "
                            + "If it is still available, Refresh it to keep it live.", LISTING_UPDATES)),
            Map.entry("listing.expired", new Template(
                    "\"{{listingTitle}}\" has expired",
                    "Your listing \"{{listingTitle}}\" in {{city}} is no longer shown in search. "
                            + "If it is still available, Repost it in one step, with its details and photos intact.",
                    LISTING_UPDATES)),
            // The rest of the §3.17.4 catalogue (BE3-08): every id a producer may send.
            Map.entry("auth.email_verify", new Template(
                    "Confirm your email address",
                    "Confirm that this is your email address for Nivas by opening this link within "
                            + "{{expiresInMinutes}} minutes: {{url}} If you did not ask for this, ignore this email.")),
            Map.entry("auth.welcome", new Template(
                    "Welcome to Nivas",
                    "Your Nivas account is ready. Save searches to hear about new homes first, "
                            + "or post your property for free.")),
            Map.entry("auth.password_changed", new Template(
                    "Your Nivas password was changed",
                    "The password of your Nivas account was changed and your other sessions were signed out. "
                            + "If this was not you, reset your password now and contact us.", SECURITY)),
            Map.entry("auth.contact_changed", new Template(
                    "Your Nivas contact details were changed",
                    "The {{field}} on your Nivas account was changed. "
                            + "If this was not you, reset your password now and contact us.", SECURITY)),
            Map.entry("lead.enquiry_sent", new Template(
                    "Your enquiry for {{listingTitle}} was sent",
                    "We sent your enquiry about \"{{listingTitle}}\" in {{city}} to the seller. "
                            + "Never pay a token amount before you have seen the home and its papers.")),
            Map.entry("saved_search.alert", new Template(
                    "{{matchCount}} new {{matchCount|home|homes}} for \"{{savedSearchName}}\"",
                    "{{matchCount}} new {{matchCount|listing matches|listings match}} your saved search "
                            + "\"{{savedSearchName}}\". "
                            + "Have a look before someone else does.", ALERTS)),
            Map.entry("shortlist.price_drop", new Template(
                    "Price reduced: {{listingTitle}}",
                    "\"{{listingTitle}}\" in {{city}}, on your shortlist, is now {{price}}.", ALERTS)),
            Map.entry("listing.live", new Template(
                    "\"{{listingTitle}}\" is live",
                    "Your listing \"{{listingTitle}}\" in {{city}} is now shown in search. "
                            + "Reply to enquiries quickly; it is the best way to find the right person.",
                    LISTING_UPDATES)),
            // Copy for listing-service's notices (be1 request, BE1-11/BE1-15).
            Map.entry("moderation.takedown", new Template(
                    "\"{{listingTitle}}\" was taken down",
                    "We removed your listing \"{{listingTitle}}\" because {{reason}}. "
                            + "Our listing policy explains what is allowed. If you think this is a mistake, "
                            + "you can appeal through the grievance page.")),
            // To each signed-in reporter: the outcome only, never the reason (be1 request).
            Map.entry("moderation.report_outcome", new Template(
                    "Update on your report",
                    "Thank you for reporting \"{{listingTitle}}\". We reviewed it. Outcome: {{outcomeText}}.")),
            // To the seller, when reports hide the listing for review.
            Map.entry("moderation.report_received", new Template(
                    "\"{{listingTitle}}\" is hidden while we review it",
                    "Several people reported your listing \"{{listingTitle}}\", so it is hidden from search "
                            + "while we review it. We will tell you the outcome.")),
            Map.entry("billing.plan_expiring", new Template(
                    "{{packageName}} ends on {{expiresOn}}",
                    "Your {{packageName}} plan ends on {{expiresOn}}. Renew it to keep its benefits.",
                    LISTING_UPDATES)),
            Map.entry("billing.quota_reached", new Template(
                    "You have used all listings in {{packageName}}",
                    "You have used every listing included in {{packageName}}. "
                            + "Upgrade or wait for a listing to end to post another.", LISTING_UPDATES)),
            Map.entry("billing.boost_started", new Template(
                    "Your boost for \"{{listingTitle}}\" has started",
                    "\"{{listingTitle}}\" is now promoted on {{surface}} until {{endsOn}}.", LISTING_UPDATES)),
            Map.entry("billing.boost_ended", new Template(
                    "Your boost for \"{{listingTitle}}\" has ended",
                    "The promotion of \"{{listingTitle}}\" on {{surface}} has ended. "
                            + "See how it did in your dashboard.", LISTING_UPDATES)),
            // be2 (BE2-19): replaces billing.refund. {{reasonSentence}} is monetization's buyer-facing
            // reason, ended with a full stop; {{paymentAmount}} and {{receiptReference}} as for the receipt.
            Map.entry("billing.refund_issued", new Template(
                    "Refund: {{packageName}}",
                    "{{reasonSentence}} Your payment{{paymentAmount}} for {{packageName}} is being refunded "
                            + "in full and should reach you within 5–7 working days. "
                            + "Refund for {{receiptReference}}.")),
            Map.entry("seller.weekly_digest", new Template(
                    "Your week on Nivas",
                    "This week your listings were viewed {{views}} times and received {{leads}} enquiries.",
                    LISTING_UPDATES)));

    /** Every id in the §3.17.4 catalogue; {@code TemplateRegistryTest} renders each one. */
    public static final java.util.List<String> CATALOGUE = java.util.List.of(
            "otp.sign_in", "otp.verify_phone", "otp.lead_contact",
            "auth.password_reset_email", "auth.password_reset_sms", "auth.email_verify", "auth.welcome",
            "auth.password_changed", "auth.contact_changed",
            "lead.new", "lead.contact_revealed", "lead.enquiry_sent",
            "saved_search.alert", "shortlist.price_drop",
            "listing.live", "listing.expiring", "listing.expired",
            "moderation.takedown", "moderation.report_outcome", "moderation.report_received",
            "billing.receipt", "billing.plan_expiring", "billing.quota_reached", "billing.boost_started",
            "billing.boost_ended", "billing.refund_issued", "seller.weekly_digest");

    /** The category of a template; unknown ids count as TRANSACTIONAL (no unsubscribe offered). */
    public static NotificationCategory category(String templateId) {
        Template template = templateId == null ? null : TEMPLATES.get(templateId);
        return template == null ? NotificationCategory.TRANSACTIONAL : template.category();
    }

    public boolean knows(String templateId) {
        return templateId != null && TEMPLATES.containsKey(templateId);
    }

    public RenderedMessage render(String templateId, Map<String, String> params, NotificationChannel channel) {
        Map<String, String> values = derived(templateId, params == null ? Map.of() : params);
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
        // A reporter is not the seller: the url listing-service sends is the
        // seller's dashboard, so the outcome links nowhere (be1 request).
        String link = templateId != null && NO_LINK.contains(templateId) ? null : values.get(LINK_PARAM);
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

    /** Templates whose amount and reference are worded by {@link #derived}. */
    static final java.util.Set<String> PAYMENT_NOTICES = java.util.Set.of("billing.receipt", "billing.refund_issued");

    /**
     * Wording worked out from the producer's raw values (PM-SELLER-06). A receipt
     * or refund notice shows the amount as {@code ₹3,499} (Indian grouping, no
     * {@code .00} when whole; from {@code amountPaise} if sent, else {@code amount}
     * in rupees) and the invoice number of the payment, never the order's internal
     * id: without {@code invoiceNumber} it says "your order". The email layouts read
     * {@code paymentAmountText} and {@code invoiceText}, each set only when known.
     */
    public static Map<String, String> derived(String templateId, Map<String, String> params) {
        if (templateId == null || !PAYMENT_NOTICES.contains(templateId)) {
            return params;
        }
        Map<String, String> values = new java.util.HashMap<>(params);
        values.remove("paymentAmountText");
        values.remove("invoiceText");
        java.util.Optional<String> amount = Money.rupees(params.get("amountPaise"), params.get("amount"))
                .map(rupees -> Money.format(rupees, params.get("currency")));
        amount.ifPresent(text -> values.put("paymentAmountText", text));
        values.put("paymentAmount", amount.map(text -> " of " + text).orElse(""));
        String invoice = params.get("invoiceNumber");
        boolean hasInvoice = invoice != null && !invoice.isBlank();
        if (hasInvoice) {
            values.put("invoiceText", invoice.strip());
        }
        values.put("receiptReference", hasInvoice ? "invoice " + invoice.strip() : "your order");
        String reason = params.get("reason");
        String sentence = reason == null ? "" : reason.strip();
        if (!sentence.isEmpty() && !sentence.matches(".*[.!?]$")) {
            sentence += ".";
        }
        values.put("reasonSentence", sentence);
        return values;
    }

    /** Templates whose parameters are secrets and must not outlive the delivery. */
    public static boolean isSensitive(String templateId) {
        return templateId != null && (templateId.startsWith("otp.") || templateId.startsWith("auth.password_reset"));
    }
}
