package com.nivas.notification.whatsapp;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Which of our parameters fill each approved WhatsApp template, in order
 * ({{1}}, {{2}}, ...). WhatsApp sends only templates Meta has approved, so the
 * wording lives there; what we send is the template's name and these values.
 *
 * <p>Deliberately narrow: a buyer's name, phone or message is never a
 * parameter (a seller reads those in the app), nor is a seller's text.
 * Codes go in the body and in the copy-code button, as Meta's authentication
 * templates require.
 */
final class WhatsAppTemplates {

    /** One template's parameters; {@code codeButton} adds the copy-code button for codes. */
    record Shape(List<String> body, boolean codeButton) {
    }

    private static final Shape CODE = new Shape(List.of("code"), true);

    static final Map<String, Shape> SHAPES = Map.of(
            "otp.sign_in", CODE,
            "otp.verify_phone", CODE,
            "otp.lead_contact", CODE,
            "lead.new", new Shape(List.of("listingTitle", "city"), false),
            "lead.contact_revealed", new Shape(List.of("listingTitle", "city"), false),
            "saved-search.alert", new Shape(List.of("matchCount", "savedSearchName"), false),
            "saved_search.alert", new Shape(List.of("matchCount", "savedSearchName"), false),
            "shortlist.price_drop", new Shape(List.of("listingTitle", "city", "dropPercent"), false));

    private WhatsAppTemplates() {
    }

    /** Our id for a template, with older names mapped to the current one. */
    static String canonical(String templateId) {
        return "otp.login".equals(templateId) ? "otp.sign_in" : templateId;
    }

    static Optional<Shape> shape(String templateId) {
        return templateId == null ? Optional.empty() : Optional.ofNullable(SHAPES.get(canonical(templateId)));
    }

    /**
     * A value as WhatsApp accepts it: no line breaks or tabs, no runs of more
     * than four spaces (the API rejects both), at most 200 characters.
     */
    static String clean(String value) {
        String text = value == null ? "" : value.replaceAll("[\\r\\n\\t]+", " ").replaceAll(" {4,}", "   ").strip();
        if (text.isEmpty()) {
            return "-";
        }
        return text.length() <= 200 ? text : text.substring(0, 199) + "…";
    }
}
