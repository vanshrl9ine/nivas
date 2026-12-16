package com.nivas.notification.sms;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.nivas.notification.template.OtpMasking;

/**
 * Every SMS text the platform sends, exactly as registered on the DLT portal
 * (TRAI rules: the sent text must match the registered template, with each
 * {@code {#var#}} filled in order and at most 30 characters).
 *
 * <p>Versioned constants, not editable copy: changing a string here means
 * registering the new text and its new DLT template id first, then changing
 * {@code NIVAS_SMS_DLT_TEMPLATE_IDS}. {@code SmsTemplateTextTest} pins every
 * string so an accidental edit fails the build instead of the vendor.
 */
public final class SmsTemplates {

    /** The sign-in code: the one SMS that may use the whole platform cap (review B3-W1-9). */
    public static final String SIGN_IN = "otp.sign_in";

    /** DLT's limit on one variable's length. */
    static final int MAX_VAR_LENGTH = 30;
    static final String VAR = "{#var#}";

    /**
     * @param text   the registered text
     * @param params the template parameter that fills each {@code {#var#}}, in order
     */
    public record SmsTemplate(String text, List<String> params) {
    }

    static final Map<String, SmsTemplate> TEMPLATES = Map.of(
            "otp.sign_in", new SmsTemplate(
                    "{#var#} is your Nivas sign-in code. It expires in {#var#} minutes. "
                            + "Do not share it with anyone. - Nivas",
                    List.of("code", "expiresInMinutes")),
            "otp.verify_phone", new SmsTemplate(
                    "{#var#} is your code to confirm this number on Nivas. It expires in {#var#} minutes. "
                            + "Do not share it with anyone. - Nivas",
                    List.of("code", "expiresInMinutes")),
            "otp.lead_contact", new SmsTemplate(
                    "{#var#} is your Nivas code to contact the seller. It expires in {#var#} minutes. "
                            + "Do not share it with anyone. - Nivas",
                    List.of("code", "expiresInMinutes")),
            "auth.password_reset_sms", new SmsTemplate(
                    "{#var#} is your Nivas password reset code. It expires in {#var#} minutes. "
                            + "If you did not ask for it, ignore this message. - Nivas",
                    List.of("code", "expiresInMinutes")),
            "lead.new", new SmsTemplate(
                    "New enquiry on Nivas for {#var#} in {#var#}. Open your leads on Nivas to respond. - Nivas",
                    List.of("listingTitle", "city")),
            "lead.contact_revealed", new SmsTemplate(
                    "A signed-in buyer viewed your number for {#var#} in {#var#} on Nivas. Expect a call. - Nivas",
                    List.of("listingTitle", "city")));

    /** Older ids producers may still send, and the registered template they mean. */
    static final Map<String, String> ALIASES = Map.of("otp.login", "otp.sign_in");

    private SmsTemplates() {
    }

    /** The registered id for a template id (resolving aliases). */
    public static String canonical(String templateId) {
        return templateId == null ? null : ALIASES.getOrDefault(templateId, templateId);
    }

    public static Optional<SmsTemplate> find(String templateId) {
        return templateId == null ? Optional.empty() : Optional.ofNullable(TEMPLATES.get(canonical(templateId)));
    }

    /** The text to send: each variable filled in order, single-line, cut to DLT's 30 characters. */
    public static String render(SmsTemplate template, Map<String, String> params) {
        StringBuilder out = new StringBuilder();
        String text = template.text();
        int from = 0;
        for (String name : template.params()) {
            int at = text.indexOf(VAR, from);
            out.append(text, from, at).append(variable(params == null ? null : params.get(name)));
            from = at + VAR.length();
        }
        return out.append(text.substring(from)).toString();
    }

    /** {@link #render} with secrets masked, for logs. */
    public static String renderMasked(SmsTemplate template, Map<String, String> params) {
        return OtpMasking.mask(render(template, params), params);
    }

    static String variable(String value) {
        if (value == null) {
            return "";
        }
        String flat = value.replaceAll("\\s+", " ").strip();
        // Cut, not ellipsised: one non-GSM character would turn the message into
        // a Unicode SMS at more than twice the cost.
        return flat.length() <= MAX_VAR_LENGTH ? flat : flat.substring(0, MAX_VAR_LENGTH).strip();
    }
}
